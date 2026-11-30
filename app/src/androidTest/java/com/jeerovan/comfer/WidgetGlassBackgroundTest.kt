package com.jeerovan.comfer

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WidgetGlassBackgroundTest {
    @get:Rule val compose = createComposeRule()
    @Test fun mainProcessesInputWhileColorListenerConnectsAndDisconnects() {
        fun mainCanRespond(): Boolean {
            val pulse = CountDownLatch(1)
            Handler(Looper.getMainLooper()).post { pulse.countDown() }
            return pulse.await(2, TimeUnit.SECONDS)
        }
        val added = CompletableFuture<Boolean>()
        val removed = CompletableFuture<Boolean>()
        val source = object : WallpaperColorSource {
            override suspend fun current() = Color.Black
            override fun observe(onColor: (Color?) -> Unit): () -> Unit {
                added.complete(mainCanRespond())
                return { removed.complete(mainCanRespond()) }
            }
        }
        var enabled by mutableStateOf(true)
        compose.setContent { rememberSystemGlassBackground(enabled, source) }
        val responsiveDuringAdd = added.get(8, TimeUnit.SECONDS)
        compose.runOnIdle { enabled = false }
        compose.waitForIdle()
        val responsiveDuringRemove = removed.get(8, TimeUnit.SECONDS)
        assertEquals("Main must respond during both wallpaper service calls",
            listOf(true, true), listOf(responsiveDuringAdd, responsiveDuringRemove))
    }
    @Test fun disablingDuringRegistrationCleansUpAndIgnoresLateCallback() {
        val registering = CountDownLatch(1)
        val release = CountDownLatch(1)
        val removed = CountDownLatch(1)
        val source = object : WallpaperColorSource {
            override suspend fun current() = Color.Red
            override fun observe(onColor: (Color?) -> Unit): () -> Unit {
                registering.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                return { onColor(Color.Blue); removed.countDown() }
            }
        }
        var enabled by mutableStateOf(true)
        var visible: Color? = null
        compose.setContent {
            val color = rememberSystemGlassBackground(enabled, source)
            SideEffect { visible = color }
        }
        try {
            assertTrue(registering.await(5, TimeUnit.SECONDS))
            compose.runOnIdle { enabled = false }
            compose.waitForIdle()
        } finally { release.countDown() }
        assertTrue(removed.await(5, TimeUnit.SECONDS))
        compose.runOnIdle { assertNull(visible) }
    }

    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }
    private class Source : WallpaperColorSource {
        @Volatile var reads = 0
        @Volatile var subscriptions = 0
        @Volatile var removals = 0
        var color = Color.Red
        @Volatile var pending: CompletableDeferred<Color?>? = null
        @Volatile var listener: ((Color?) -> Unit)? = null
        override suspend fun current(): Color? { reads++; return pending?.await() ?: color }
        override fun observe(onColor: (Color?) -> Unit): () -> Unit {
            subscriptions++; listener = onColor
            return { removals++; listener = null }
        }
    }

    @Test fun noPollingOrIdleRecompositionAndNoObserverWhilePausedOrDisabled() {
        val owner = Owner()
        val source = Source()
        var enabled by mutableStateOf(true)
        var actual: Color? = null
        var compositions = 0
        compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                val color = rememberSystemGlassBackground(enabled, source)
                SideEffect { actual = color; compositions++ }
            }
        }
        compose.waitUntil(5_000) { actual == Color.Red }
        val settled = compositions
        compose.mainClock.advanceTimeBy(60_000)
        compose.runOnIdle {
            assertEquals(1, source.reads)
            assertEquals(1, source.subscriptions)
            assertEquals("Static glass must not keep recomposing", settled, compositions)
            source.listener?.invoke(Color.Blue)
        }
        compose.waitUntil(5_000) { actual == Color.Blue }
        compose.runOnIdle {
            owner.registry.currentState = Lifecycle.State.CREATED
        }
        compose.waitUntil(5_000) { source.listener == null && source.removals == 1 }
        compose.mainClock.advanceTimeBy(60_000)
        compose.runOnIdle {
            assertEquals(1, source.reads)
            source.color = Color.Green
            owner.registry.currentState = Lifecycle.State.RESUMED
        }
        compose.waitUntil(5_000) { actual == Color.Green }
        compose.runOnIdle { enabled = false }
        compose.waitUntil(5_000) { actual == null && source.listener == null }
        compose.mainClock.advanceTimeBy(60_000)
        compose.runOnIdle { assertEquals(2, source.reads); assertEquals(2, source.removals) }
    }

    @Test fun callbackWinsOverSlowInitialReadAndUnavailableColorClearsOldTint() {
        val owner = Owner()
        val source = Source().apply { pending = CompletableDeferred() }
        var actual: Color? = null
        compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                val color = rememberSystemGlassBackground(true, source)
                SideEffect { actual = color }
            }
        }
        compose.waitUntil(5_000) { source.reads == 1 }
        compose.runOnIdle { source.listener?.invoke(Color.Blue) }
        compose.runOnIdle { source.pending!!.complete(Color.Red) }
        compose.waitUntil(5_000) { actual == Color.Blue }
        compose.runOnIdle { source.listener?.invoke(null) }
        compose.waitUntil(5_000) { actual == null }
    }
}
