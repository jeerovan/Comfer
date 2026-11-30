package com.jeerovan.comfer

import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.ui.graphics.Color
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Before
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class WeatherWidgetRefreshTest {
    @Before fun allowWeatherLocation() = grantWeatherPermissionForTest()
    @Test fun homeRespondsDuringSlowForecastSetupAndReceivesTemperatureOnMain() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val responsive = CountDownLatch(1)
        val delivered = CountDownLatch(1)
        val onMain = AtomicBoolean()
        var temperature = Double.NaN
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    WeatherWidget(
                        SettingsUiState(weatherLatitude = 0.0, weatherLongitude = 0.0),
                        Color.White, editMode = false, onLocationChanged = {},
                        onTemperatureChanged = {
                            temperature = it
                            onMain.set(Looper.myLooper() == Looper.getMainLooper())
                            delivered.countDown()
                        },
                        fetchWeather = { _, _ ->
                            entered.countDown()
                            check(release.await(10, TimeUnit.SECONDS))
                            CurrentWeather(22.0, 22.0, 60, 4.0, 2, 1)
                        },
                    )
                }
            }
            try {
                assertTrue("Widget started the forecast", entered.await(8, TimeUnit.SECONDS))
                Handler(Looper.getMainLooper()).post { responsive.countDown() }
                assertTrue("Main must respond while forecast setup is pending", responsive.await(2, TimeUnit.SECONDS))
            } finally {
                release.countDown()
            }
            assertTrue("Widget received forecast", delivered.await(5, TimeUnit.SECONDS))
            assertTrue("Deliver temperature on Main", onMain.get())
            assertEquals(22.0, temperature, 0.0)
        }
    }

    @Test fun changingLocationDiscardsTheLateForecastFromThePreviousLocation() {
        val latitude = mutableDoubleStateOf(1.0)
        val oldRequest = AtomicReference<Job>()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val updated = CountDownLatch(1)
        val temperatures = CopyOnWriteArrayList<Double>()
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    WeatherWidget(
                        SettingsUiState(weatherLatitude = latitude.doubleValue, weatherLongitude = 0.0),
                        Color.White, editMode = false, onLocationChanged = {},
                        onTemperatureChanged = {
                            temperatures.add(it)
                            if (it == 24.0) updated.countDown()
                        },
                        fetchWeather = { lat, _ ->
                            val temperature = if (lat == 1.0) {
                                oldRequest.set(currentCoroutineContext().job)
                                entered.countDown()
                                check(release.await(10, TimeUnit.SECONDS))
                                18.0
                            } else 24.0
                            CurrentWeather(temperature, temperature, 60, 4.0, 2, 1)
                        },
                    )
                }
            }
            try {
                assertTrue("First forecast started", entered.await(5, TimeUnit.SECONDS))
                scenario.onActivity { latitude.doubleValue = 2.0 }
                assertTrue("New location received its forecast", updated.await(5, TimeUnit.SECONDS))
            } finally {
                release.countDown()
            }
            runBlocking { withTimeout(5_000) { oldRequest.get().join() } }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            assertEquals(listOf(24.0), temperatures.toList())
        }
    }
}

internal fun grantWeatherPermissionForTest() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val permission = android.Manifest.permission.ACCESS_COARSE_LOCATION
    val context = instrumentation.targetContext
    if (context.checkSelfPermission(permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
        check(context.packageName.endsWith(".notificationtest"))
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
            "pm grant ${context.packageName} $permission")).use { it.readBytes() }
        check(context.checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED)
    }
}
