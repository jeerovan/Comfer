package com.jeerovan.comfer

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.*
import org.junit.Test

class WidgetGlassColorTest {
    @Test fun initialWidgetColorsAndGlassAreEnabled() {
        val settings = SettingsUiState()
        assertTrue(settings.showThemedText)
        assertTrue(settings.widgetGlassEffect)
    }

    @Test fun glassTransmitsLessOfThePhotoAsTheStrokesGetSmaller() {
        for ((finish, alpha) in listOf(
            WidgetGlassFinish.Clock to .82f, WidgetGlassFinish.Date to .90f,
            WidgetGlassFinish.Detail to .93f, WidgetGlassFinish.Symbol to .98f,
        )) {
            for (background in listOf(Color.White, null)) {
                val colors = GlassTextColors(Color.Black, background, finish)
                assertEquals(alpha, colors.fill.minOf { it.second.alpha }, .005f)
                assertTrue(colors.rim.all { it.second.alpha >= .83f })
                val faded = GlassTextColors(Color.Black.copy(alpha = .4f), background, finish)
                assertEquals(.4f * alpha, faded.fill.minOf { it.second.alpha }, .005f)
            }
        }
    }

    @Test fun glassReducesTransparencyWhenTheInkIsAlreadyCloseToTheContrastLimit() {
        val gray = Color(0xff777777)
        val date = GlassTextColors(Color.Black, gray, WidgetGlassFinish.Date)
        assertTrue(date.fill.minOf { it.second.alpha } > .90f)
        for (finish in WidgetGlassFinish.entries) {
            val colors = GlassTextColors(Color.Black, gray, finish)
            for ((_, stop) in colors.fill) {
                val luminance = stop.compositeOver(gray).luminance()
                val minimum = if (finish == WidgetGlassFinish.Clock) 3f else 4.5f
                assertTrue((gray.luminance() + .05f) / (luminance + .05f) >= minimum)
            }
        }
    }

    @Test fun glassNeverChangesTheBaseInkOrIntroducesAWallpaperHue() {
        val sky = Color(0xff98c0d8)
        val hue = Color(0xff186888)
        val palette = WallpaperThemeColors(0, 0, 0, 0, hue.toArgb(), 0, 0xff90b8d0.toInt(), sky.toArgb())
        for (themed in listOf(false, true)) {
            val solid = SettingsUiState(autoWallpapers = true, themedColors = palette, showThemedText = themed,
                widgetGlassEffect = false)
            val glass = solid.copy(widgetGlassEffect = true)
            val base = if (themed) hue else Color.White
            val ink = widgetGlassColor(solid, base)
            assertEquals(ink, widgetGlassColor(glass, base))
            assertTrue((sky.luminance() + .05f) / (ink.luminance() + .05f) >= 4.5f)
            assertEquals(themed, ink.blue > ink.red)
            val lighting = GlassTextColors(ink, glass.glassTextBackground)
            assertEquals(ink, lighting.ink)
            for ((_, stop) in lighting.fill) {
                assertTrue(stop.compositeOver(sky).luminance() >= ink.luminance() - .002f)
            }
        }
    }

    @Test fun glassEdgeRemainsVisibleWhereThePhotoMatchesTheTextInsteadOfTheDominantSwatch() {
        for ((background, tint) in listOf(
            Color(0xff102018) to Color(0xff807020),
            Color(0xffffedc2) to Color(0xff805028),
        )) {
            val colors = GlassTextColors(tint, background)
            val faded = GlassTextColors(tint.copy(alpha = .4f), background)
            for ((i, stop) in colors.rim.withIndex()) {
                val edge = stop.second.compositeOver(colors.ink).luminance()
                val body = colors.ink.luminance()
                assertTrue("Rim at ${stop.first} over ${colors.ink}",
                    (maxOf(body, edge) + .05f) / (minOf(body, edge) + .05f) >= 3f)
                assertEquals(stop.second.alpha * .4f, faded.rim[i].second.alpha, .005f)
            }
        }
    }

    @Test fun combinedGlassSeparatesTheRenderedFillFromTheWallpaperAndKeepsOpacity() {
        for (background in listOf(Color.White, Color.Black, Color(0xffffedc2), Color(0xff301343),
            Color(0xff747474), Color(0xff787878), Color(0xff24a093))) {
            for (tint in listOf(background, Color(0xffcc44aa), Color(0xff306dea))) {
                val colors = GlassTextColors(tint, background)
                val faded = GlassTextColors(tint.copy(alpha = .4f), background)
                val hidden = GlassTextColors(tint.copy(alpha = 0f), background)
                for ((index, stop) in colors.fill.withIndex()) {
                    val actual = stop.second.compositeOver(background).luminance()
                    val bg = background.luminance()
                    assertTrue("Fill at ${stop.first} for $tint over $background",
                        (maxOf(actual, bg) + .05f) / (minOf(actual, bg) + .05f) >= 4.5f)
                    assertEquals(stop.second.alpha * .4f, faded.fill[index].second.alpha, .005f)
                }
                assertTrue((hidden.fill + hidden.rim).all { it.second.alpha == 0f })
                assertTrue(colors.rim.map { it.second }.distinct().size > 1)
                assertArrayEquals(widgetGlassStops(tint), GlassTextColors(tint, null).fill)
                assertArrayEquals(widgetGlassStops(tint, true), GlassTextColors(tint, null).rim)
            }
        }
    }

    @Test fun wallpaperColorsKeepTheVibrantTextTintInsteadOfTheDominantBackground() {
        val palette = WallpaperThemeColors(0, 0, 0, 0, 0xffb83dbd.toInt(),
            Color.Black.toArgb(), Color.Black.toArgb())
        val settings = SettingsUiState(autoWallpapers = true, widgetGlassEffect = true,
            showThemedText = true, themedColors = palette)
        for (alpha in listOf(1f, .4f, 0f)) {
            val foreground = Color(palette.textFg).copy(alpha = alpha)
            val result = widgetGlassColor(settings, foreground)
            assertEquals(foreground.alpha, result.alpha, .005f)
            assertTrue(result.red > result.green + .25f && result.blue > result.green + .25f)
            assertTrue((result.luminance() + .05f) / .05f >= 4.5f)
        }
        val bluePalette = palette.copy(textFg = 0xff406de0.toInt())
        val blue = widgetGlassColor(settings.copy(themedColors = bluePalette), Color(bluePalette.textFg))
        assertTrue(blue.blue > blue.red + .3f && blue.blue > blue.green + .2f)
        assertTrue((blue.luminance() + .05f) / .05f >= 4.5f)
        val legible = Color(0xff79cbff)
        assertEquals(legible, widgetGlassColor(settings, legible))
        assertNotEquals(Color(palette.textFg), widgetGlassColor(settings.copy(showThemedText = false), Color.White))
    }

    private fun settings(background: Color?, enabled: Boolean = true) = SettingsUiState(
        autoWallpapers = true, widgetGlassEffect = enabled, showThemedText = false,
        themedColors = WallpaperThemeColors(0, 0, 0, 0, 0, 0, background?.toArgb()))

    @Test fun glassAloneRespondsToBrightnessWithoutBorrowingTheWallpaperHue() {
        val red = widgetGlassColor(settings(Color(0xff300808)), Color.White)
        val blue = widgetGlassColor(settings(Color(0xff081030)), Color.White)
        assertEquals(Color.White, red)
        assertEquals(red, blue)
        assertEquals(Color.Black, widgetGlassColor(settings(Color.Yellow), Color.White))
    }

    @Test fun tintKeepsOpacityAndSeparatesFromLightDarkAndBoundaryBackgrounds() {
        for (background in listOf(Color.Black, Color.White, Color.Gray, Color.Red, Color.Cyan,
            Color(0xff747474), Color(0xff123456))) {
            val tint = widgetGlassColor(settings(background), Color.White.copy(alpha = .3f))
            assertEquals(.3f, tint.alpha, .005f)
            val a = tint.luminance(); val b = background.luminance()
            assertTrue("Base-color contrast for $background", (maxOf(a, b) + .05f) / (minOf(a, b) + .05f) >= 4.5f)
        }
        assertEquals(0f, widgetGlassColor(settings(Color.Blue), Color.Transparent).alpha, 0f)
    }

    @Test fun offOrUnavailableBackgroundPreservesTheExistingTextColor() {
        val original = Color(0xffcc88aa).copy(alpha = .6f)
        assertEquals(Color.White.copy(alpha = original.alpha),
            widgetGlassColor(settings(Color.Blue, enabled = false), original))
        assertEquals(original, widgetGlassColor(settings(null), original))
        assertEquals(original, widgetGlassColor(SettingsUiState(), original))
        assertEquals(original, widgetGlassColor(SettingsUiState(), original, Color.Transparent))
        assertEquals(original, widgetGlassColor(SettingsUiState(widgetGlassEffect = false), original, Color(0xff002040)))
        assertEquals(original, widgetGlassColor(SettingsUiState(widgetGlassEffect = true), original, Color(0xff002040)))
    }
}
