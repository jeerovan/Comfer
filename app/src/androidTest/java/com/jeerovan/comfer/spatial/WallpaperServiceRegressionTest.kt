package com.jeerovan.comfer.spatial

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.AnimatedBackground
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class WallpaperServiceRegressionTest {
    @get:Rule val compose = createComposeRule()

    @Test fun inactiveTiltDoesNotObserveLifecycleAndCanBeEnabledAgain() {
        lateinit var registry: LifecycleRegistry
        lateinit var motion: SpatialMotion
        var enabled by mutableStateOf(false)
        var visible by mutableStateOf(true)
        compose.setContent {
            val owner = remember {
                object : LifecycleOwner {
                    override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
                }.also { registry = it.lifecycle }
            }
            // An unfocused view isolates lifecycle registration from physical sensor availability.
            val context = LocalContext.current
            val unfocused = remember(context) { android.view.View(context) }
            CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalView provides unfocused) {
                if (visible) {
                    val pose = rememberSpatialTilt(enabled, "ready-scene")
                    SideEffect { motion = pose }
                }
            }
        }
        compose.runOnIdle {
            assertEquals("Disabled tilt registered a lifecycle observer", 0, registry.observerCount)
            assertEquals(androidx.compose.ui.geometry.Offset.Zero, motion.offset.value)
            enabled = true
        }
        compose.runOnIdle {
            assertEquals(1, registry.observerCount)
            enabled = false
        }
        compose.runOnIdle {
            assertEquals(0, registry.observerCount)
            assertEquals(androidx.compose.ui.geometry.Offset.Zero, motion.offset.value)
            registry.currentState = Lifecycle.State.CREATED
            registry.currentState = Lifecycle.State.RESUMED
            enabled = true
        }
        compose.runOnIdle {
            assertEquals(1, registry.observerCount)
            visible = false
        }
        compose.runOnIdle { assertEquals(0, registry.observerCount) }
    }

    @Test fun availableRotationVectorIsRegisteredAndReleasedWhenDisabled() {
        // Real sensor events can request frames continuously. Verify the OS
        // lease with a controlled clock instead of waiting for physical stillness.
        compose.mainClock.autoAdvance = false
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val manager = instrumentation.targetContext.getSystemService(android.hardware.SensorManager::class.java)
        val sensor = listOf(android.hardware.Sensor.TYPE_GAME_ROTATION_VECTOR,
            android.hardware.Sensor.TYPE_ROTATION_VECTOR,
            android.hardware.Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR)
            .firstNotNullOfOrNull { manager.getDefaultSensor(it) }
        org.junit.Assume.assumeNotNull(sensor)
        val uid = android.os.Process.myUid()
        fun hasActiveLease(): Boolean {
            // Inspect the running app's OS registration, not merely sensor availability
            // or a direct test registration. This fails on geomagnetic-only phones if
            // rememberSpatialTilt silently stops after looking for gyroscope sensors.
            val text = instrumentation.uiAutomation.executeShellCommand("dumpsys sensorservice").use {
                android.os.ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().readText()
            }
            return text.substringBefore("Previous Registrations:")
                .split("Connection Number:").drop(1).any { connection ->
                    connection.contains("| uid $uid |") &&
                        connection.lineSequence().any { line ->
                            line.contains(sensor!!.name) && (line.contains("status: active") ||
                                // Android 37 lists the current sensor lease with
                                // session durations instead of a status field.
                                (connection.contains("| has sensor access: true") &&
                                    connection.contains("Session Start:")))
                        }
                }
        }
        var enabled by mutableStateOf(true)
        try {
            compose.setContent { rememberSpatialTilt(enabled, "physical-sensor-regression") }
            compose.waitUntil("Spatial tilt must register an available rotation-vector sensor", 10_000) { hasActiveLease() }
            compose.runOnIdle { enabled = false }
            compose.mainClock.advanceTimeBy(32)
            compose.waitUntil("Disabling 3D must release its physical sensor", 5_000) { !hasActiveLease() }
        } finally {
            compose.runOnIdle { enabled = false }
            compose.mainClock.advanceTimeBy(32)
        }
    }

    @Test fun disabledTiltNeverAcquiresSensorService() {
        val queries = AtomicInteger()
        val context = object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? {
                if (name == Context.SENSOR_SERVICE) queries.incrementAndGet()
                return super.getSystemService(name)
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                rememberSpatialTilt(enabled = false, scene = "disabled")
            }
        }
        compose.runOnIdle { assertEquals("Disabled motion must not initialize sensors", 0, queries.get()) }
    }

    @Test fun wallpaperOnlyObservesPowerWhileItOwnsAnEnabledOrbit() {
        // A live orbit keeps requesting frames and never becomes idle on its own.
        compose.mainClock.autoAdvance = false
        val starts = AtomicInteger()
        val stops = AtomicInteger()
        val context = receiverContext({ starts.incrementAndGet() }, { stops.incrementAndGet() })
        val parentOrbit = mutableDoubleStateOf(0.0)
        var supplied by mutableStateOf(false)
        var enabled by mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                AnimatedBackground(null, 0, enabled, 100f, 100f,
                    externalOrbit = if (supplied) parentOrbit else null)
            }
        }
        compose.mainClock.advanceTimeBy(32)
        compose.waitUntil("Standalone motion needs one receiver", 5_000) { starts.get() == 1 }
        compose.runOnIdle { supplied = true }
        compose.mainClock.advanceTimeBy(32)
        compose.waitUntil("Parent now owns the orbit, release the redundant receiver", 5_000) {
            stops.get() == 1
        }
        compose.runOnIdle {
            enabled = false
            supplied = false
        }
        compose.mainClock.advanceTimeBy(32)
        compose.runOnIdle { enabled = true }
        compose.mainClock.advanceTimeBy(32)
        compose.waitUntil("Standalone motion must recover", 5_000) { starts.get() == 2 }
        compose.runOnIdle { enabled = false }
        compose.mainClock.advanceTimeBy(32)
        compose.waitUntil("Static wallpaper needs no receiver", 5_000) { stops.get() == 2 }
        assertEquals(2, starts.get())
    }

    @Test fun wallpaperReceiverSetupAndCleanupNeverRunOnMain() {
        val registrationThreads = CopyOnWriteArrayList<Boolean>()
        val cleanupThreads = CopyOnWriteArrayList<Boolean>()
        val context = object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
            override fun getApplicationContext(): Context = this
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?): Intent? {
                registrationThreads.add(Looper.myLooper() == Looper.getMainLooper())
                return null
            }
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?, permission: String?, scheduler: Handler?): Intent? =
                registerReceiver(receiver, filter)
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?, permission: String?, scheduler: Handler?, flags: Int): Intent? =
                registerReceiver(receiver, filter)
            override fun unregisterReceiver(receiver: BroadcastReceiver?) {
                cleanupThreads.add(Looper.myLooper() == Looper.getMainLooper())
            }
        }
        var visible by mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                if (visible) rememberWallpaperActive()
            }
        }
        compose.waitUntil(5_000) { registrationThreads.isNotEmpty() }
        compose.runOnIdle { visible = false }
        compose.waitUntil(5_000) { cleanupThreads.isNotEmpty() }
        assertEquals(listOf(false), registrationThreads.toList())
        assertEquals(listOf(false), cleanupThreads.toList())
    }

    @Test fun activeTiltLookupCannotBlockMainAndDisabledTiltDoesNotRetryIt() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val queries = CopyOnWriteArrayList<Boolean>()
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? {
                if (name != Context.SENSOR_SERVICE) return super.getSystemService(name)
                queries.add(Looper.myLooper() == Looper.getMainLooper())
                entered.countDown()
                try { check(release.await(10, TimeUnit.SECONDS)) }
                finally { finished.countDown() }
                return null // A device without a rotation sensor remains usable.
            }
        }
        var enabled by mutableStateOf(true)
        var visible by mutableStateOf(true)
        try {
            compose.setContent {
                val owner = remember {
                    object : LifecycleOwner {
                        override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
                    }
                }
                val attachedView = LocalView.current
                val view = remember(attachedView) { object : android.view.View(context) {
                    override fun getDisplay() = attachedView.display
                    override fun hasWindowFocus() = true
                } }
                CompositionLocalProvider(LocalContext provides context, LocalView provides view,
                    LocalLifecycleOwner provides owner) {
                    if (visible) rememberSpatialTilt(enabled, "slow-sensor")
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            // runOnIdle would hang if lookup still occupied Main.
            compose.runOnIdle { enabled = false }
            compose.runOnIdle { visible = false }
            assertEquals(listOf(false), queries.toList())
        } finally {
            release.countDown()
            assertTrue(finished.await(5, TimeUnit.SECONDS))
        }
        compose.runOnIdle { visible = true } // Remount with motion disabled.
        compose.runOnIdle { assertEquals(1, queries.size) }
    }

    @Test fun cancellationDuringReceiverSetupReleasesTheLateRegistration() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cleaned = CountDownLatch(1)
        val cleanupThreads = CopyOnWriteArrayList<Boolean>()
        val context = receiverContext(
            register = { entered.countDown(); check(release.await(10, TimeUnit.SECONDS)) },
            unregister = {
                cleanupThreads.add(Looper.myLooper() == Looper.getMainLooper())
                cleaned.countDown()
            },
        )
        val job = launch(Dispatchers.Default) { wallpaperEnvironment(context).collect() }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            job.cancel()
            val responsive = CountDownLatch(1)
            Handler(Looper.getMainLooper()).post { responsive.countDown() }
            assertTrue(responsive.await(2, TimeUnit.SECONDS))
            assertEquals(1L, cleaned.count) // Cleanup cannot overtake registration.
        } finally { release.countDown(); withTimeout(5_000) { job.join() } }
        assertTrue(cleaned.await(5, TimeUnit.SECONDS))
        assertEquals(listOf(false), cleanupThreads.toList())
    }

    @Test fun receiverFailureDisablesMotionAndNextSubscriptionCanRecover() = runBlocking {
        val registrations = AtomicInteger()
        val cleanups = AtomicInteger()
        val context = receiverContext(register = {
            if (registrations.incrementAndGet() == 1) throw SecurityException("Injected service rejection")
        }, unregister = { cleanups.incrementAndGet() })
        assertEquals(WallpaperEnvironment(false, false), withTimeout(5_000) { wallpaperEnvironment(context).first() })
        assertEquals(0, cleanups.get()) // Registration never succeeded.
        withTimeout(5_000) { wallpaperEnvironment(context).first() }
        assertEquals(2, registrations.get())
        assertEquals(1, cleanups.get())
    }

    @Test fun motionGateRefreshesAfterPauseAndReducedMotionChangesInBothDirections() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val resolver = instrumentation.targetContext.contentResolver
        val key = Settings.Global.ANIMATOR_DURATION_SCALE
        val original = Settings.Global.getString(resolver, key)
        var locale by mutableStateOf("en")
        var active = false
        var direction: LayoutDirection? = null
        lateinit var lifecycle: LifecycleRegistry
        fun setScale(value: String?) {
            val command = if (value == null) "settings delete global $key"
                else "settings put global $key ${value.toFloat()}"
            android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
                .bufferedReader().use { it.readText() }
            assertEquals(value?.toFloat(), Settings.Global.getString(resolver, key)?.toFloat())
        }
        try {
            setScale("1")
            compose.setContent {
                val owner = remember {
                    object : LifecycleOwner {
                        override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
                    }.also { lifecycle = it.lifecycle }
                }
                SpatialTestLocale(locale) {
                    CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                        val current = rememberWallpaperActive()
                        val currentDirection = LocalLayoutDirection.current
                        SideEffect { active = current; direction = currentDirection }
                    }
                }
            }
            for (tag in listOf("en", "ar")) {
                compose.runOnIdle { locale = tag }
                compose.waitUntil(5_000) { active }
                compose.runOnIdle {
                    assertEquals(if (tag == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr, direction)
                    lifecycle.currentState = Lifecycle.State.STARTED
                }
                compose.waitUntil(5_000) { !active }
                setScale("0")
                compose.runOnIdle { lifecycle.currentState = Lifecycle.State.RESUMED }
                compose.runOnIdle { assertFalse(active) }
                setScale("1")
                compose.waitUntil(5_000) { active }
                setScale("0")
                compose.waitUntil(5_000) { !active }
                setScale("1")
                compose.waitUntil(5_000) { active }
            }
        } finally {
            setScale(original)
        }
    }

    private fun receiverContext(register: () -> Unit, unregister: () -> Unit): Context =
        object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
            override fun getApplicationContext(): Context = this
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?): Intent? {
                register()
                return null
            }
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?, permission: String?, scheduler: Handler?): Intent? =
                registerReceiver(receiver, filter)
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?, permission: String?, scheduler: Handler?, flags: Int): Intent? =
                registerReceiver(receiver, filter)
            override fun unregisterReceiver(receiver: BroadcastReceiver?) { unregister() }
        }
}
