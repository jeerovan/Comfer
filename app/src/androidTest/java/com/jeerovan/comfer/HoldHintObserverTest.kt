package com.jeerovan.comfer

import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HoldHintObserverTest {
    private fun processObserverCount(): Int {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val dump = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("dumpsys content"))
            .bufferedReader().use { reader ->
                reader.lineSequence().filter { it.contains("settings/global/animator_duration_scale:") }.toList()
            }
        check(dump.isNotEmpty()) { "Android did not expose the animation-scale observer inventory" }
        return dump.count { it.contains("pid=${Process.myPid()} ") }
    }

    @Test fun additionalHintsShareAnimationScaleObservation() {
        val count = mutableIntStateOf(0)
        val displayed = LinkedBlockingQueue<Int>()
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    // Keep Compose's own animation observation active through the empty case.
                    rememberInfiniteTransition(label = "window").animateFloat(
                        0f, 1f, infiniteRepeatable(tween(500)), label = "independent animation",
                    )
                    val hints = count.intValue
                    Column { repeat(hints) { LongPressHint() } }
                    LaunchedEffect(hints) {
                        withFrameNanos { }
                        displayed.offer(hints)
                    }
                }
            }
            fun show(hints: Int) {
                scenario.onActivity { count.intValue = hints }
                assertEquals(hints, displayed.poll(10, TimeUnit.SECONDS))
            }
            fun awaitCount(expected: Int) {
                val end = SystemClock.elapsedRealtime() + 5_000
                var current = processObserverCount()
                while (current != expected && SystemClock.elapsedRealtime() < end) {
                    SystemClock.sleep(50)
                    current = processObserverCount()
                }
                assertEquals("Animation-scale observers after changing visible hints", expected, current)
            }
            assertEquals(0, displayed.poll(10, TimeUnit.SECONDS))
            val windowOnly = processObserverCount()
            check(windowOnly > 0) { "Compose window observation missing" }
            for (hints in listOf(1, 4, 0, 1, 0)) {
                show(hints)
                if (hints == 0) awaitCount(windowOnly)
                else assertTrue("$hints visible hints may add at most one shared observer",
                    processObserverCount() in windowOnly..(windowOnly + 1))
            }
        }
    }
}
