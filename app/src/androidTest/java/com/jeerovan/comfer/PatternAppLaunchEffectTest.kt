package com.jeerovan.comfer

import android.content.Intent
import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PatternAppLaunchEffectTest {
    @get:Rule val compose = createComposeRule()
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val resolved = CountDownLatch(1)
    private val obsoleteLaunch = CountDownLatch(1)
    private val launches = CopyOnWriteArrayList<String>()
    private val lookups = CopyOnWriteArrayList<String>()
    private val homeVisible = mutableStateOf(true)
    private var circleTarget: String? = "slow"
    private lateinit var gesture: (String) -> Unit
    private lateinit var registry: LifecycleRegistry

    private fun showHome() {
        val owner = object : LifecycleOwner { override val lifecycle get() = registry }
        compose.runOnUiThread {
            registry = LifecycleRegistry(owner)
            registry.currentState = Lifecycle.State.RESUMED
        }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                if (homeVisible.value) {
                    val open = rememberPatternAppLaunch(
                        packageFor = { if (it == "Center") circleTarget else it },
                        resolve = { target ->
                            check(Looper.myLooper() != Looper.getMainLooper())
                            lookups += target
                            if (target == "slow") {
                                entered.countDown()
                                check(release.await(8, TimeUnit.SECONDS))
                                resolved.countDown()
                            }
                            if (target == "missing") null else Intent(target)
                        },
                        start = { intent ->
                            check(Looper.myLooper() == Looper.getMainLooper())
                            launches += requireNotNull(intent.action)
                            if (intent.action == "slow") obsoleteLaunch.countDown()
                        },
                    )
                    SideEffect { gesture = open }
                }
            }
        }
        compose.runOnIdle { gesture("Center") }
        compose.waitUntil(5_000) { entered.count == 0L }
    }

    @After fun unblockWorker() { release.countDown() }

    private fun finishObsoleteLookup() {
        release.countDown()
        assertTrue(resolved.await(3, TimeUnit.SECONDS))
        assertFalse("late result started an app", obsoleteLaunch.await(350, TimeUnit.MILLISECONDS))
    }

    private fun checkNextGestureWorks() {
        compose.runOnIdle { gesture("current") }
        compose.waitUntil(3_000) { launches.isNotEmpty() }
        assertEquals(listOf("current"), launches.toList())
    }

    @Test fun secondGestureLaunchesWhileFirstLookupIsBlocked() {
        showHome()
        checkNextGestureWorks()
        finishObsoleteLookup()
    }

    @Test fun pausedAndResumedHomeDiscardsEarlierGesture() {
        showHome()
        compose.runOnIdle {
            registry.currentState = Lifecycle.State.STARTED
            registry.currentState = Lifecycle.State.RESUMED
        }
        finishObsoleteLookup()
        checkNextGestureWorks()
    }

    @Test fun leavingAndReopeningHomeDiscardsEarlierGesture() {
        showHome()
        compose.runOnIdle { homeVisible.value = false }
        compose.runOnIdle { homeVisible.value = true }
        finishObsoleteLookup()
        checkNextGestureWorks()
    }

    @Test fun changedMissingAndUnassignedTargetsDoNotLaunchAnApp() {
        showHome()
        compose.runOnIdle { circleTarget = null }
        finishObsoleteLookup()
        compose.runOnIdle { gesture("Center") }
        compose.runOnIdle { gesture("missing") }
        compose.waitUntil(3_000) { "missing" in lookups }
        checkNextGestureWorks()
        assertEquals(listOf("slow", "missing", "current"), lookups.toList())
    }
}
