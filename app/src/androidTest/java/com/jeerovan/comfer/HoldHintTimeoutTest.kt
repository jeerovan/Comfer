package com.jeerovan.comfer

import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class HoldHintTimeoutTest {
    @get:Rule val compose = createComposeRule()

    @Test fun visibleHintFollowsChangedHoldDurationWithoutReadingItOnMain() {
        val timeout = AtomicLong(400)
        val observed = AtomicLong()
        val mainReads = AtomicInteger()
        val reads = AtomicInteger()
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val platform = LocalViewConfiguration.current
            val config = remember(platform) {
                object : ViewConfiguration by platform {
                    override val longPressTimeoutMillis: Long
                        get() {
                            reads.incrementAndGet()
                            if (Looper.myLooper() == Looper.getMainLooper()) mainReads.incrementAndGet()
                            return timeout.get().also(observed::set)
                        }
                }
            }
            CompositionLocalProvider(LocalViewConfiguration provides config) { LongPressHint(Modifier.testTag("guide")) }
        }

        val ring = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)
            and hasAnyAncestor(hasTestTag("guide")), useUnmergedTree = true)
        fun frames(count: Int) = List(count) {
            compose.mainClock.advanceTimeBy(64)
            ring.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        }
        val shortCycle = frames(40)
        assertTrue("The ring must be moving", shortCycle.distinct().size > 3)
        assertEquals(400L, observed.get())
        timeout.set(1200)
        val longCycles = frames(140)
        assertEquals("The same visible guide must pick up a changed duration", 1200L, observed.get())
        // At 64 ms per sample, a 400 ms fill cannot have twelve consecutive partial samples.
        assertTrue("The ring must visibly fill over the longer delay", longCycles.windowed(12).any { span ->
            span.first() > 0f && span.last() < 1f && span.zipWithNext().all { (a, b) -> b > a }
        })
        assertEquals("The guide must never wait for Android's resource lock on Main", 0, mainReads.get())
        assertTrue("A moving guide must not query the timeout every frame: ${reads.get()}", reads.get() < 20)
    }
}
