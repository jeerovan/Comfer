package com.jeerovan.comfer.spatial

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.ViewTreeObserver
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest

/** Stops accepting events immediately; service setup/cleanup never blocks composition. */
@Composable
internal fun rememberSpatialTilt(
    enabled: Boolean,
    scene: Any?,
    readRotation: (Display) -> Int = Display::getRotation,
): SpatialMotion {
    // Still and loading scenes need only a centered pose. Leaving the active
    // branch disposes its focus listener, lifecycle observer and sensor session.
    if (!enabled) return remember { SpatialMotion(mutableStateOf(Offset.Zero)) }

    val context = LocalContext.current.applicationContext
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val offset = remember(scene) { mutableStateOf(Offset.Zero) }
    val compositionScope = rememberCoroutineScope()
    DisposableEffect(context, scene, view, lifecycle, readRotation) {
        val requested = MutableStateFlow<Display?>(null)
        // Retain Compose's frame clock while doing sensor service work on IO.
        val scope = CoroutineScope(compositionScope.coroutineContext +
            SupervisorJob(compositionScope.coroutineContext[Job]) + Dispatchers.IO)
        val mainHandler = Handler(Looper.getMainLooper())
        scope.launch {
            // collectLatest waits for the previous session's finally block before
            // starting another. Every session owns its listener, even during disposal.
            requested.collectLatest { display ->
                if (display == null) return@collectLatest
                val rotation = AtomicInteger(-1)
                val session = currentCoroutineContext()
                val motion = SpatialTiltAnimation()
                val matrix = FloatArray(9)
                var frames: Job? = null // Accessed only on Main; owned by this sensor session.
                val listener = object : SensorEventListener {
                    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
                    override fun onSensorChanged(event: SensorEvent) {
                        // These callbacks explicitly run on Main. A pending service
                        // registration cannot revive motion after pause/disposal.
                        if (requested.value !== display || !session.isActive ||
                            !view.hasWindowFocus() ||
                            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                            event.values.any { !it.isFinite() }) return
                        val attachedDisplay = view.display ?: return
                        if (attachedDisplay !== display) {
                            offset.value = Offset.Zero
                            requested.value = attachedDisplay
                            return
                        }
                        val screenRotation = rotation.get()
                        if (screenRotation < 0) return
                        SensorManager.getRotationMatrixFromVector(matrix, event.values)
                        motion.tilt(matrix, screenRotation, SystemClock.elapsedRealtimeNanos())
                        if (!motion.isAtRest && frames?.isActive != true) {
                            frames = CoroutineScope(session).launch(Dispatchers.Main.immediate) {
                                var previousFrame: Long? = null
                                do {
                                    withFrameNanos { now ->
                                        if (requested.value === display && session.isActive) {
                                            // Use frame-clock deltas for animation; the sensor's
                                            // elapsed-time clock only detects interrupted input.
                                            val seconds = previousFrame?.let {
                                                (now - it).coerceAtLeast(0L) / 1_000_000_000.0
                                            } ?: 0.0
                                            previousFrame = now
                                            val (x, y) = motion.advanceBy(seconds)
                                            offset.value = Offset(x, y)
                                        }
                                    }
                                } while (requested.value === display && session.isActive && !motion.isAtRest)
                            }
                        }
                    }
                }
                var sensors: SensorManager? = null
                var registrationAttempted = false
                try {
                    sensors = context.getSystemService(SensorManager::class.java)
                    session.ensureActive()
                    val sensor = sensors?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
                        ?: sensors?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
                        // Gyroscope-free phones (for example Galaxy A13) still expose
                        // a geomagnetic vector in the same rotation-vector format.
                        ?: sensors?.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR)
                    session.ensureActive()
                    if (sensor != null) {
                        registrationAttempted = true
                        if (sensors?.registerListener(listener, sensor, 20_000, mainHandler) == true) {
                            trackTiltDisplayRotation(context, display, mainHandler, readRotation, rotation)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: RuntimeException) {
                    Log.w("SpatialTilt", "Tilt sensor unavailable", error)
                } finally {
                    // This synchronous cleanup still runs on IO when cancellation
                    // arrived while an uninterruptible service call was in flight.
                    if (registrationAttempted) {
                        try { sensors?.unregisterListener(listener) }
                        catch (error: RuntimeException) {
                            Log.w("SpatialTilt", "Could not release tilt sensor", error)
                        }
                    }
                }
            }
        }
        fun updateRegistration() {
            val next = if (view.hasWindowFocus() &&
                lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) view.display else null
            if (requested.value !== next) {
                requested.value = next
                offset.value = Offset.Zero
            }
        }
        // Direct callbacks matter: Compose may already be paused when focus/lifecycle changes.
        val observer = LifecycleEventObserver { _, _ -> updateRegistration() }
        val focus = ViewTreeObserver.OnWindowFocusChangeListener { updateRegistration() }
        val tree = view.viewTreeObserver
        lifecycle.addObserver(observer)
        tree.addOnWindowFocusChangeListener(focus)
        updateRegistration()
        onDispose {
            requested.value = null
            offset.value = Offset.Zero
            scope.cancel()
            lifecycle.removeObserver(observer)
            if (tree.isAlive) tree.removeOnWindowFocusChangeListener(focus)
        }
    }
    return remember(offset) { SpatialMotion(offset) }
}

/** Runs in the sensor session on IO. The display callback only signals that its snapshot is stale. */
private suspend fun trackTiltDisplayRotation(
    context: Context,
    display: Display,
    handler: Handler,
    readRotation: (Display) -> Int,
    rotation: AtomicInteger,
) {
    val changes = Channel<Unit>(Channel.CONFLATED)
    val listener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = Unit
        override fun onDisplayRemoved(id: Int) = Unit
        override fun onDisplayChanged(id: Int) {
            if (id == display.displayId) changes.trySend(Unit)
        }
    }
    var manager: DisplayManager? = null
    try {
        val observing = try {
            manager = context.getSystemService(DisplayManager::class.java)
            manager?.registerDisplayListener(listener, handler)
            manager != null
        } catch (error: RuntimeException) {
            Log.w("SpatialTilt", "Display change notifications unavailable", error)
            false
        }
        while (currentCoroutineContext().isActive) {
            val current = try { readRotation(display) } catch (_: RuntimeException) { -1 }
            rotation.set(current)
            if (observing && current >= 0) changes.receive()
            else withTimeoutOrNull(500) { changes.receive() }
        }
    } finally {
        changes.close()
        try { manager?.unregisterDisplayListener(listener) }
        catch (error: RuntimeException) { Log.w("SpatialTilt", "Could not release display listener", error) }
    }
}

internal data class SpatialMotion(val offset: State<Offset>)
