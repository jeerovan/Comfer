package com.jeerovan.comfer

import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalTestApi::class)
class WeatherLocationRecoveryTest {
    @get:Rule val compose = createComposeRule()

    @Test fun locationOffBlocksRequestsAndEnablingLocationResumesWithoutRecreatingHome() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assumeTrue(context.packageName.endsWith(".notificationtest") && Build.VERSION.SDK_INT >= 30 &&
            (Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish")))
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }
        val original = shell("cmd location is-location-enabled")
        check(original == "true" || original == "false")
        val calls = AtomicInteger()
        val failed = context.getString(R.string.weather_unavailable)
        try {
            shell("pm grant ${context.packageName} android.permission.ACCESS_COARSE_LOCATION")
            shell("cmd location set-location-enabled false")
            assertEquals("Device location switch", "false", shell("cmd location is-location-enabled"))
            assertEquals("Location available to this test application", WeatherAccess.LocationOff,
                WeatherLocationTracker(context).access())
            compose.setContent {
                WeatherWidget(SettingsUiState(weatherLatitude = 0.0, weatherLongitude = 0.0),
                    Color.White, editMode = false, onLocationChanged = {}, onTemperatureChanged = {},
                    fetchWeather = { _, _ ->
                        if (calls.incrementAndGet() == 1) throw IOException("Offline")
                        CurrentWeather(18.0, 17.0, 50, 4.0, 2, 1)
                    })
            }
            compose.waitUntilExactlyOneExists(hasText(context.getString(R.string.weather_enable_location)), 8_000)
            assertEquals(0, calls.get())
            shell("cmd location set-location-enabled true")
            compose.waitUntilExactlyOneExists(hasContentDescription(failed), 8_000)
            compose.onNodeWithContentDescription(failed).performClick()
            compose.onNodeWithText(context.getString(R.string.module_retry)).performClick()
            compose.waitUntilExactlyOneExists(hasText("18°C"), 8_000)
            compose.onNodeWithContentDescription(context.getString(R.string.weather_close_details)).performClick()
            compose.onNodeWithText("18°").assertIsDisplayed()
            assertEquals(2, calls.get())
        } finally {
            shell("cmd location set-location-enabled $original")
        }
    }
}
