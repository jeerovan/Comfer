package com.jeerovan.comfer

import android.content.Intent
import android.os.ParcelFileDescriptor
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class HomeClockSubscriptionTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    private fun receivers(): Set<String> {
        val descriptor = instrumentation.uiAutomation.executeShellCommand(
            "dumpsys activity broadcasts ${context.packageName}")
        val dump = ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
        val actions = listOf(Intent.ACTION_TIME_TICK, Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_DATE_CHANGED, Intent.ACTION_TIMEZONE_CHANGED)
        return dump.substringBefore("Receiver Resolver Table:").split("* ReceiverList{").drop(1)
            .filter { block -> actions.all { block.contains("Action: \"$it\"") } }
            .map { it.substringBefore(' ') }.toSet()
    }

    @Test fun builtInDateAndClockShareOneVisibleReceiver() {
        check(context.packageName.endsWith(".notificationtest"))
        compose.waitUntil(30_000) { StartupCoordinator.isReady }
        val scenario = compose.activityRule.scenario
        val keys = listOf(PreferenceManager.CUSTOM_WIDGETS, "analog_clock")
        val previous = keys.associateWith { key ->
            if (PreferenceManager.hasKey(context, key)) PreferenceManager.getBoolean(context, key, false) else null
        }
        try {
            keys.forEach { PreferenceManager.setBoolean(context, it, false) }
            scenario.recreate()
            val settings = compose.runOnUiThread { ViewModelProvider(compose.activity)[SettingsViewModel::class.java] }
            compose.waitUntil(20_000) { settings.uiState.value.widgetIds.containsAll(listOf("date", "time")) &&
                receivers().isNotEmpty() }
            compose.waitForIdle()
            val initial = receivers()
            assertEquals("Home clock receivers", 1, initial.size)
            compose.runOnUiThread { settings.showAnalog(true) }
            compose.waitUntil(5_000) { settings.uiState.value.showAnalog }
            compose.waitForIdle()
            assertEquals(initial, receivers())
            scenario.moveToState(Lifecycle.State.CREATED)
            compose.waitUntil(10_000) { receivers().isEmpty() }
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitUntil(10_000) { receivers().size == 1 }
            compose.runOnUiThread { settings.setCustomWidgets(true) }
            compose.waitUntil(10_000) { settings.uiState.value.hasCustomWidgets && receivers().isEmpty() }
            compose.runOnUiThread { settings.setCustomWidgets(false) }
            compose.waitUntil(10_000) { !settings.uiState.value.hasCustomWidgets && receivers().size == 1 }
            compose.waitForIdle()
            assertEquals(1, receivers().size)
        } finally {
            previous.forEach { (key, value) ->
                if (value == null) PreferenceManager.clear(context, key)
                else PreferenceManager.setBoolean(context, key, value)
            }
        }
    }
}
