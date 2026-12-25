package com.jeerovan.comfer

import android.graphics.Bitmap
import android.location.LocationManager
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.*
import androidx.core.location.LocationManagerCompat
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File

@RunWith(Parameterized::class)
class HomeGlassWidgetsTest(private val direction: LayoutDirection) {
    @get:Rule val compose = createComposeRule()
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}")
        fun directions() = listOf(arrayOf(LayoutDirection.Ltr), arrayOf(LayoutDirection.Rtl))
    }
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val tags = listOf("weather", "battery", "notifications")

    @Test fun brightSkyKeepsTheSameReadableWidgetInkWithAndWithoutGlass() {
        val sky = Color(0xff98c0d8)
        val hue = Color(0xff186888)
        val palette = WallpaperThemeColors(0, 0, 0, 0, hue.toArgb(), Color.White.toArgb(),
            0xff90b8d0.toInt(), sky.toArgb())
        var useHue by mutableStateOf(false)
        var glass by mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                val settings = SettingsUiState(autoWallpapers = true, showThemedText = useHue,
                    widgetGlassEffect = glass, themedColors = palette, timeFontSize = 46,
                    dateFontSize = 20, weatherFontSize = 22, weatherTemperatureC = 27.0,
                    batteryFontSize = 22, showBatteryIcon = true, showBatteryPercentage = true,
                    notificationSize = 22, hasNotificationAccess = true)
                val fg = if (useHue) hue else Color.White
                Column(Modifier.fillMaxSize().background(sky).testTag("host"),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center) {
                    Box(Modifier.testTag("clock")) { TextClock(settings, fg, false) }
                    Box(Modifier.testTag("date")) { WidgetDate(settings, fg, false) }
                    Box(Modifier.testTag("weather")) {
                        WeatherWidget(settings, fg, false, onLocationChanged = {}, onTemperatureChanged = {})
                    }
                    Box(Modifier.testTag("battery")) {
                        BatteryStatusContent(settings, fg, false, BatteryState(65, false))
                    }
                    Box(Modifier.testTag("notifications")) {
                        NotificationIconRow(settings = settings, foregroundColor = fg, showBorder = false)
                    }
                }
            }
        }
        awaitHostVisible(sky.toArgb())
        val bounds = (tags + listOf("clock", "date")).associateWith {
            compose.onNodeWithTag(it).fetchSemanticsNode().boundsInRoot
        }
        for (themed in listOf(false, true)) for (finish in listOf(false, true)) {
            compose.runOnIdle { useHue = themed; glass = finish }
            for ((tag, area) in bounds) {
                val bitmap = capture(tag)
                val pixels = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                bitmap.recycle()
                val visible = pixels.count {
                    val c = Color(it)
                    val matching = if (themed) c.blue - c.red > .18f && c.green > c.red
                        else maxOf(c.red, c.green, c.blue) - minOf(c.red, c.green, c.blue) < .04f
                    matching && (sky.luminance() + .05f) / (c.luminance() + .05f) >= 4.5f
                }
                assertTrue("$tag themed=$themed glass=$finish readable pixels=$visible",
                    visible > pixels.size / 250)
                assertEquals(area, compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot)
            }
        }
    }

    @Test fun wallpaperColorsSwitchPreservesVibrantTintAcrossAllGlassWidgets() {
        var wallpaperColors by mutableStateOf(false)
        var vibrant by mutableStateOf(Color(0xffcc44aa))
        val widgetTags = listOf("clock", "date") + tags
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                MaterialTheme {
                    val palette = WallpaperThemeColors(0, 0, 0, 0, vibrant.toArgb(),
                        Color.Black.toArgb(), Color.Black.toArgb())
                    val settings = SettingsUiState(autoWallpapers = true, widgetGlassEffect = true,
                        showThemedText = wallpaperColors, themedColors = palette,
                        timeFontSize = 40, dateFontSize = 18,
                        weatherTemperatureC = 27.0, weatherFontSize = 18,
                        batteryFontSize = 20, showBatteryIcon = true, showBatteryPercentage = true,
                        notificationSize = 16, hasNotificationAccess = true)
                    val foreground = if (wallpaperColors) Color(palette.textFg) else Color.White
                    Column(Modifier.fillMaxSize().background(Color(0xff142032)).testTag("host"),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center) {
                        Box(Modifier.testTag("clock")) { TextClock(settings, foreground, false) }
                        Box(Modifier.testTag("date")) { WidgetDate(settings, foreground, false) }
                        Box(Modifier.testTag("weather")) {
                            WeatherWidget(settings, foreground, false, onLocationChanged = {}, onTemperatureChanged = {})
                        }
                        Box(Modifier.testTag("battery")) {
                            BatteryStatusContent(settings, foreground, false, BatteryState(65, false))
                        }
                        Box(Modifier.testTag("notifications")) {
                            NotificationIconRow(settings = settings, foregroundColor = foreground, showBorder = false)
                        }
                        Box(Modifier.widthIn(max = 300.dp)) {
                            SettingSwitch(context.getString(R.string.title_wallpaper_colors), wallpaperColors) {
                                wallpaperColors = it
                            }
                        }
                    }
                }
            }
        }
        awaitHostVisible()
        fun huePixels(tag: String, pink: Boolean): Int {
            val bitmap = capture(tag)
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            bitmap.recycle()
            return pixels.count {
                val red = android.graphics.Color.red(it)
                val green = android.graphics.Color.green(it)
                val blue = android.graphics.Color.blue(it)
                if (pink) red > green + 50 && blue > green + 30
                else blue > red + 50 && blue > green + 30
            }
        }
        val bounds = widgetTags.associateWith { compose.onNodeWithTag(it).fetchSemanticsNode().boundsInRoot }
        widgetTags.forEach { assertEquals("Neutral background starts untinted: $it", 0, huePixels(it, true)) }
        compose.onNode(isToggleable()).performClick().assertIsOn()
        widgetTags.forEach {
            assertTrue("Wallpaper colors adds the vibrant pink to $it", huePixels(it, true) > 3)
            assertEquals("Color does not move $it", bounds.getValue(it), compose.onNodeWithTag(it).fetchSemanticsNode().boundsInRoot)
        }
        save("wallpaper-colors-pink")
        // The dominant background stays black while the wallpaper's vibrant swatch changes.
        compose.runOnIdle { vibrant = Color(0xff306dea) }
        widgetTags.forEach { assertTrue("New wallpaper changes $it to blue", huePixels(it, false) > 3) }
        save("wallpaper-colors-blue")
        compose.onNode(isToggleable()).performClick().assertIsOff()
        widgetTags.forEach { assertEquals("Disabling wallpaper colors restores adaptive glass: $it", 0, huePixels(it, false)) }
    }

    @Test fun wallpaperTintMatchingThePhotoKeepsReadableGlassText() {
        var background by mutableStateOf(Color(0xff142032))
        var sample by mutableStateOf(background)
        var vibrant by mutableStateOf(background)
        var curved by mutableStateOf(false)
        var patterned by mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                val palette = WallpaperThemeColors(0, 0, 0, 0, vibrant.toArgb(),
                    contrastingTitleColor(sample).toArgb(), sample.toArgb())
                val settings = SettingsUiState(autoWallpapers = true, showThemedText = true,
                    widgetGlassEffect = true, themedColors = palette, timeFontSize = 46,
                    timeRadius = if (curved) 190 else 0, dateFontSize = 18,
                    weatherTemperatureC = 27.0, weatherFontSize = 22,
                    batteryFontSize = 22, showBatteryIcon = false, showBatteryPercentage = true)
                val wall = if (patterned) Modifier.background(Brush.linearGradient(
                    List(30) { if (it % 2 == 0) background else Color(0xff512550) }
                )) else Modifier.background(background)
                Column(Modifier.fillMaxSize().then(wall).testTag("host"),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center) {
                    val foreground = Color(palette.textFg)
                    Box(Modifier.testTag("clock")) { TextClock(settings, foreground, false) }
                    Box(Modifier.testTag("date")) { WidgetDate(settings, foreground, false) }
                    Box(Modifier.testTag("weather")) {
                        WeatherWidget(settings, foreground, false, onLocationChanged = {}, onTemperatureChanged = {})
                    }
                    Box(Modifier.testTag("battery")) {
                        BatteryStatusContent(settings, foreground, false, BatteryState(65, false))
                    }
                }
            }
        }
        awaitHostVisible()
        fun checkPhoto(tint: Color, bend: Boolean, dominant: Color = tint, text: Color = tint) {
            compose.runOnIdle {
                background = tint
                curved = bend
                patterned = bend && dominant == tint
                sample = dominant
                vibrant = text
            }
            // Compare against the brightest band of the dark pattern.
            val base = if (patterned) Color(0xff512550).luminance() else tint.luminance()
            for (tag in listOf("clock", "date", "weather", "battery")) {
                val bitmap = capture(tag)
                val pixels = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                bitmap.recycle()
                val visible = pixels.count {
                    val ink = Color(it).luminance()
                    (maxOf(ink, base) + .05f) / (minOf(ink, base) + .05f) >= 4.5f
                }
                assertTrue("$tag on $tint: only $visible high-contrast pixels of ${pixels.size}",
                    visible > pixels.size / 100)
            }
        }
        checkPhoto(Color(0xffffedc2), bend = false)
        checkPhoto(Color(0xff301343), bend = true)
        // A bright sky behind the digits on a mostly dark wallpaper, and the inverse.
        checkPhoto(Color(0xffded9d4), false, Color(0xff102018), Color(0xff807020))
        checkPhoto(Color(0xff202730), true, Color(0xffffedc2), Color(0xff805028))
    }

    @Test fun sharedSwitchTintOpacityAndGeometryAcrossLayouts() {
        var glass by mutableStateOf(false)
        var tint by mutableStateOf(Color(0xff300808))
        var transparent by mutableStateOf(false)
        var vertical by mutableStateOf(false)
        var large by mutableStateOf(false)
        var light by mutableStateOf(false)
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalLayoutDirection provides direction,
                LocalDensity provides Density(density.density, if (large) 1.5f else 1f)) {
                MaterialTheme {
                    val settings = SettingsUiState(widgetGlassEffect = glass,
                        autoWallpapers = false, monochrome = false,
                        weatherTemperatureC = 27.0, weatherFontSize = 20,
                        batteryFontSize = 24, showBatteryIcon = true, showBatteryPercentage = true,
                        notificationSize = 16, notificationLayoutId = if (vertical) 2 else 1,
                        hasNotificationAccess = true,
                        weatherAlpha = if (transparent) 0 else 100,
                        batteryAlpha = if (transparent) 0 else 100,
                        notificationAlpha = if (transparent) 0 else 100)
                    Column(Modifier.fillMaxSize().background(if (light) Color(0xffe2dfd4) else Color(0xff142032)).testTag("host"),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center) {
                        Box(Modifier.testTag("weather")) {
                            WeatherWidget(settings, Color.White, false, onLocationChanged = {},
                                onTemperatureChanged = {}, glassBackground = tint)
                        }
                        Box(Modifier.testTag("battery")) {
                            BatteryStatusContent(settings, Color.White, false, BatteryState(65, false), tint)
                        }
                        Box(Modifier.testTag("notifications")) {
                            NotificationIconRow(settings = settings, foregroundColor = Color.White,
                                showBorder = false, glassBackground = tint)
                        }
                    }
                }
            }
        }
        awaitHostVisible()
        for (scaled in listOf(false, true)) for (column in listOf(false, true)) {
            compose.runOnIdle { large = scaled; vertical = column; glass = false }
            val bounds = tags.map { compose.onNodeWithTag(it).fetchSemanticsNode().boundsInRoot }
            val solid = tags.map(::capture)
            compose.runOnIdle { glass = true }
            val host = compose.onNodeWithTag("host").fetchSemanticsNode().boundsInRoot
            tags.forEachIndexed { i, tag ->
                val actual = compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertEquals("Stable $tag placement", bounds[i], actual)
                assertEquals("Centered $tag", host.center.x, actual.center.x, .5f)
                assertTrue("Visible $tag", host.contains(actual.topLeft) && host.contains(actual.bottomRight))
                // UI Automation can still see the previous Surface frame after
                // Compose is idle on A30. Wait only while the old pixels persist.
                val deadline = SystemClock.uptimeMillis() + 1_500
                var shaded = capture(tag)
                while (solid[i].sameAs(shaded) && SystemClock.uptimeMillis() < deadline) {
                    shaded.recycle()
                    shaded = capture(tag)
                }
                if (solid[i].sameAs(shaded)) {
                    val dir = File(context.cacheDir, "widget-glass-evidence").apply { mkdirs() }
                    File(dir, "failure-$direction-$tag-solid.png").outputStream().use { solid[i].compress(Bitmap.CompressFormat.PNG, 100, it) }
                    File(dir, "failure-$direction-$tag-glass.png").outputStream().use { shaded.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    save("failure-$tag-$scaled-$column")
                }
                assertFalse("$tag responds to glass switch (large=$scaled vertical=$column)", solid[i].sameAs(shaded))
                shaded.recycle()
                solid[i].recycle()
            }
            compose.onAllNodesWithText("27°").assertCountEquals(1)
            compose.onAllNodesWithText("65%").assertCountEquals(1)
        }
        compose.runOnIdle { large = false; vertical = false }
        val red = tags.map(::capture)
        save("red")
        compose.runOnIdle { tint = Color(0xff081030) }
        tags.forEachIndexed { i, tag ->
            assertTrue("$tag does not borrow the system wallpaper hue", red[i].sameAs(capture(tag)))
            red[i].recycle()
        }
        save("blue")
        compose.runOnIdle { tint = Color(0xffe2dfd4); light = true }
        tags.forEach { compose.onNodeWithTag(it).assertIsDisplayed() }
        save("light")
        compose.runOnIdle { tint = Color(0xff081030); light = false }
        compose.runOnIdle { glass = false }
        val off = tags.map(::capture)
        compose.runOnIdle { tint = Color(0xff300808) }
        tags.forEachIndexed { i, tag ->
            assertTrue("$tag retains chosen color with glass off", off[i].sameAs(capture(tag)))
            off[i].recycle()
        }
        compose.runOnIdle { glass = true; transparent = true }
        // A full-screen UI Automation screenshot also includes Android's system bars.
        // Check the complete app surface for any remaining fill or shadow.
        val hidden = if (android.os.Build.VERSION.SDK_INT >= 26) {
            compose.onNodeWithTag("host").captureToImage().asAndroidBitmap()
        } else {
            capture("host")
        }
        val pixels = IntArray(hidden.width * hidden.height)
        hidden.getPixels(pixels, 0, hidden.width, 0, 0, hidden.width, hidden.height)
        assertTrue("Zero opacity hides all widget fills and shadows", pixels.all { it == 0xff142032.toInt() })
        hidden.recycle()
    }

    @Test fun batteryWarningsAndWeatherDetailsSurviveGlass() {
        grantWeatherPermissionForTest()
        var battery by mutableStateOf(BatteryState(5, false))
        var temperature by mutableStateOf<Double?>(null)
        var icon by mutableStateOf(true)
        var percent by mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                MaterialTheme {
                    val settings = SettingsUiState(widgetGlassEffect = true, batteryFontSize = 40,
                        showBatteryIcon = icon, showBatteryPercentage = percent,
                        weatherTemperatureC = temperature, weatherUseFahrenheit = true)
                    Column(Modifier.fillMaxSize().background(Color(0xff142032)).testTag("host"),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center) {
                        Box(Modifier.testTag("battery-state")) {
                            BatteryStatusContent(settings, Color.White, false, battery, Color(0xff081030))
                        }
                        WeatherWidget(settings, Color.White, false, onLocationChanged = {}, onTemperatureChanged = {})
                    }
                }
            }
        }
        awaitHostVisible()
        fun hasRed(): Boolean {
            val bitmap = capture("battery-state")
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            bitmap.recycle()
            return pixels.any { android.graphics.Color.red(it) > android.graphics.Color.blue(it) + 50 &&
                android.graphics.Color.red(it) > android.graphics.Color.green(it) + 50 }
        }
        assertTrue("Low battery stays red", hasRed())
        compose.runOnIdle { battery = BatteryState(100, true) }
        assertTrue("Charging bolt stays red", hasRed())
        compose.runOnIdle { battery = BatteryState(100, false) }
        assertFalse("Normal battery uses wallpaper tint", hasRed())
        compose.runOnIdle { battery = BatteryState(0, false); icon = false }
        compose.onNodeWithText("0%").assertIsDisplayed()
        compose.runOnIdle { battery = BatteryState(-1, false) }
        compose.onNodeWithText("-1%").assertDoesNotExist()
        compose.runOnIdle { battery = BatteryState(65, false); icon = true; percent = false }
        compose.onNodeWithText("65%").assertDoesNotExist()
        // Granting coarse permission does not turn on the system Location switch.
        if (LocationManagerCompat.isLocationEnabled(context.getSystemService(LocationManager::class.java)!!)) {
            compose.onNodeWithContentDescription(context.getString(R.string.weather_waiting_for_location)).assertIsDisplayed()
        } else {
            compose.onNodeWithText(context.getString(R.string.weather_enable_location)).assertIsDisplayed()
        }
        compose.runOnIdle { temperature = 27.0 }
        compose.onNodeWithText("81°").performClick()
        compose.onNodeWithText(context.getString(R.string.weather_details_title)).assertIsDisplayed()
        compose.onNodeWithContentDescription(context.getString(R.string.weather_close_details)).performClick()
        compose.onNodeWithText("81°").assertIsDisplayed()
    }

    private fun awaitHostVisible(background: Int = 0xff142032.toInt()) {
        compose.waitForIdle()
        val host = compose.onNodeWithTag("host").fetchSemanticsNode().boundsInWindow
        // The first activity's enter animation can outlast Compose idleness on both devices.
        compose.waitUntil(10_000) {
            val screen = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            val ready = screen != null && screen.getPixel(host.left.toInt() + 4, host.top.toInt() + 4) == background
            screen?.recycle()
            ready
        }
    }

    private fun capture(tag: String): Bitmap {
        compose.waitForIdle()
        SystemClock.sleep(250)
        val b = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInWindow
        val screen = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        return Bitmap.createBitmap(screen, b.left.toInt(), b.top.toInt(), b.width.toInt(), b.height.toInt())
            .also { if (it !== screen) screen.recycle() }
    }
    private fun save(name: String) {
        val bitmap = capture("host")
        val dir = File(context.cacheDir, "widget-glass-evidence").apply { mkdirs() }
        File(dir, "home-$direction-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
}
