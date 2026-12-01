package com.jeerovan.comfer

import android.os.ParcelFileDescriptor
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class BatteryWidgetSubscriptionTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val previous = mutableMapOf<String, Boolean?>()

    @Before fun enableBuiltInBattery() {
        check(context.packageName.endsWith(".notificationtest"))
        compose.waitUntil(30_000) { StartupCoordinator.isReady }
        val settings = mapOf(PreferenceManager.CUSTOM_WIDGETS to false,
            "show_battery_icon" to false, "show_battery_percentage" to true,
            PreferenceManager.FEEDBACK_DIALOG to true)
        settings.forEach { (key, value) ->
            previous[key] = if (PreferenceManager.hasKey(context, key))
                PreferenceManager.getBoolean(context, key, false) else null
            PreferenceManager.setBoolean(context, key, value)
        }
        compose.activityRule.scenario.recreate()
        awaitCount(1)
    }

    @After fun restoreSettings() {
        previous.forEach { (key, value) ->
            if (value == null) PreferenceManager.clear(context, key)
            else PreferenceManager.setBoolean(context, key, value)
        }
    }

    // Android exposes each registered filter with its receiver identity on the following lines.
    private fun receivers(): Set<String> {
        val descriptor = instrumentation.uiAutomation.executeShellCommand(
            "dumpsys activity broadcasts ${context.packageName}")
        val dump = ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
        return dump.substringBefore("Receiver Resolver Table:").split("* ReceiverList{").drop(1)
            .filter { it.contains("Action: \"android.intent.action.BATTERY_CHANGED\"") }
            .map { it.substringBefore(' ') }.toSet()
    }

    private fun awaitCount(count: Int) = compose.waitUntil(15_000) { receivers().size == count }

    @Test fun drawerAndHomeKeepOneReceiver() {
        val initial = receivers()
        compose.onNodeWithTag("home-gesture-surface").performTouchInput { swipeUp() }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("home-gesture-surface").fetchSemanticsNodes().isEmpty()
        }
        assertEquals(initial, receivers())
        Espresso.pressBack()
        compose.onNodeWithTag("home-gesture-surface").assertExists()
        assertEquals(initial, receivers())
    }

    @Test fun stoppedLauncherAndHiddenBatteryReleaseTheReceiver() {
        val scenario = compose.activityRule.scenario
        scenario.moveToState(Lifecycle.State.CREATED)
        awaitCount(0)
        scenario.moveToState(Lifecycle.State.RESUMED)
        awaitCount(1)
        val model = compose.runOnUiThread { ViewModelProvider(compose.activity)[SettingsViewModel::class.java] }
        fun change(action: SettingsViewModel.() -> Unit) = compose.runOnUiThread { model.action() }
        change { setShowBatteryPercentage(false) }
        awaitCount(0)
        change { setShowBatteryIcon(true) }
        awaitCount(1)
        change { setCustomWidgets(true) }
        awaitCount(0)
        change { setCustomWidgets(false) }
        awaitCount(1)
    }
}
