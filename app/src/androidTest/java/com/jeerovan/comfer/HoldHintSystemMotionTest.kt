package com.jeerovan.comfer

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.view.allViews
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.tasks.TaskGestureGuide
import com.jeerovan.comfer.tasks.TaskGuide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** A Compose test clock supplies its own animation context. Use the real window for Android's setting. */
@RunWith(Parameterized::class)
class HoldHintSystemMotionTest(private val direction: LayoutDirection) {
    @Test fun disabledAnimationsKeepAFullRingAtTheOrigin() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val key = Settings.Global.ANIMATOR_DURATION_SCALE
        val original = Settings.Global.getString(instrumentation.targetContext.contentResolver, key)
        fun shell(command: String) {
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
                .use { it.readBytes() }
        }
        try {
            shell("settings put global $key 0")
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        CompositionLocalProvider(LocalLayoutDirection provides direction) {
                            Box(Modifier.size(300.dp).testTag("area"), contentAlignment = Alignment.TopCenter) {
                                TaskGestureGuide(TaskGuide.REORDER, 120f, onShown = {})
                            }
                        }
                    }
                }
                var firstFrameAt = 0L
                var lastFrameAt = 0L
                val deadline = SystemClock.elapsedRealtime() + 8_000
                var samples = 0
                do {
                    scenario.onActivity { activity ->
                        val root = activity.window.decorView.allViews.filterIsInstance<RootForTest>().firstOrNull()
                        val nodes = root?.semanticsOwner?.getAllSemanticsNodes(mergingEnabled = false).orEmpty()
                        val area = nodes.firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == "area" }
                        val hand = nodes.firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == "tasks-guide-reorder" }
                        val ring = nodes.firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) }
                        if (area != null && hand != null && ring != null && area.boundsInRoot.height > 0f) {
                            assertEquals(area.boundsInRoot.top, hand.boundsInRoot.top, 1f)
                            assertEquals(area.boundsInRoot.center.x, hand.boundsInRoot.center.x, 1f)
                            assertEquals(1f, ring.current, .01f)
                            lastFrameAt = SystemClock.elapsedRealtime()
                            if (samples++ == 0) firstFrameAt = lastFrameAt
                        }
                    }
                    if (samples >= 3 && lastFrameAt - firstFrameAt >= 2_200) break
                    SystemClock.sleep(70)
                } while (SystemClock.elapsedRealtime() < deadline)
                assertTrue("Observed the stationary ring across a full gesture cycle",
                    samples >= 3 && lastFrameAt - firstFrameAt >= 2_200)
            }
        } finally {
            shell(if (original == null) "settings delete global $key" else "settings put global $key $original")
        }
    }

    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}")
        fun directions() = listOf(arrayOf(LayoutDirection.Ltr), arrayOf(LayoutDirection.Rtl))
    }
}
