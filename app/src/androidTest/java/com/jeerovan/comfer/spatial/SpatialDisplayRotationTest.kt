package com.jeerovan.comfer.spatial

import android.app.UiAutomation
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.view.Display
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SpatialDisplayRotationTest {
    @get:Rule val compose = createComposeRule()

    private val sensors get() = InstrumentationRegistry.getInstrumentation().targetContext
        .getSystemService(SensorManager::class.java)

    private fun availableSensor(): Sensor {
        val sensor = listOf(Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR,
            Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR).firstNotNullOfOrNull(sensors::getDefaultSensor)
        assumeNotNull(sensor)
        return requireNotNull(sensor)
    }

    @Test fun steadyTiltDoesNotQueryDisplayRotationOnMainOrForEverySensorSample() {
        compose.mainClock.autoAdvance = false
        val sensor = availableSensor()
        val threads = CopyOnWriteArrayList<Boolean>()
        val read: (Display) -> Int = { display ->
            threads.add(Looper.myLooper() == Looper.getMainLooper())
            display.rotation
        }
        val enabled = mutableStateOf(true)
        compose.setContent { rememberSpatialTilt(enabled.value, "sensor-stream", read) }
        compose.waitUntil("Tilt has read its initial display rotation", 10_000) { threads.isNotEmpty() }
        val afterSetup = threads.size
        val samples = CountDownLatch(12)
        val witness = object : SensorEventListener {
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            override fun onSensorChanged(event: SensorEvent) { samples.countDown() }
        }
        try {
            assertTrue(sensors.registerListener(witness, sensor, 20_000, Handler(Looper.getMainLooper())))
            assertTrue("The OS must be delivering real sensor input", samples.await(10, TimeUnit.SECONDS))
        } finally {
            sensors.unregisterListener(witness)
            compose.runOnIdle { enabled.value = false }
            compose.mainClock.advanceTimeBy(32)
        }
        android.util.Log.i("ComferTiltTest", "Stable display stream: extraReads=${threads.size - afterSetup}, total=${threads.size}, main=${threads.count { it }}")
        assertFalse("Display rotation lookup reached the main looper. Calls during 12 samples: ${threads.size - afterSetup}", threads.contains(true))
        assertTrue("Stable display queried ${threads.size - afterSetup} more times", threads.size - afterSetup < 3)
    }
    @Test fun halfTurnRefreshesRotationAndReenablingReadsItAgain() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableTilt") == "true" &&
            android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        availableSensor()
        val automation = instrumentation.uiAutomation
        val rotations = CopyOnWriteArrayList<Pair<Int, Boolean>>()
        val enabled = mutableStateOf(true)
        val read: (Display) -> Int = { display ->
            display.rotation.also { rotations += it to (Looper.myLooper() == Looper.getMainLooper()) }
        }
        compose.mainClock.autoAdvance = false
        try {
            assertTrue(automation.setRotation(UiAutomation.ROTATION_FREEZE_0))
            compose.setContent { rememberSpatialTilt(enabled.value, "display-change", read) }
            compose.waitUntil(10_000) { rotations.lastOrNull()?.first == 0 }
            assertTrue(automation.setRotation(UiAutomation.ROTATION_FREEZE_180))
            compose.waitUntil("Refresh without a width/height change", 15_000) { rotations.lastOrNull()?.first == 2 }
            compose.runOnIdle { enabled.value = false }
            compose.mainClock.advanceTimeBy(32)
            assertTrue(automation.setRotation(UiAutomation.ROTATION_FREEZE_0))
            compose.runOnIdle { enabled.value = true }
            compose.mainClock.advanceTimeBy(32)
            compose.waitUntil(10_000) { rotations.lastOrNull()?.first == 0 }
            assertTrue("Every rotation lookup stays off Main", rotations.none { it.second })
        } finally {
            automation.setRotation(UiAutomation.ROTATION_UNFREEZE)
        }
    }

    @Test fun temporarilyUnavailableRotationRecoversWhileTiltStaysEnabled() {
        availableSensor()
        val calls = CopyOnWriteArrayList<Boolean>()
        val read: (Display) -> Int = { display ->
            calls.add(Looper.myLooper() == Looper.getMainLooper())
            if (calls.size == 1) throw IllegalStateException("Display temporarily unavailable")
            display.rotation
        }
        compose.mainClock.autoAdvance = false
        compose.setContent { rememberSpatialTilt(true, "transient-display", read) }
        compose.waitUntil("Retry without a new focus event", 8_000) { calls.size >= 2 }
        assertTrue(calls.none { it })
    }

}
