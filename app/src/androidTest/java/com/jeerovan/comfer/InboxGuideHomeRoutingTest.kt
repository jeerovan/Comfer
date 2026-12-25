package com.jeerovan.comfer

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.jeerovan.comfer.notifications.NotificationInboxActivity
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class InboxGuideHomeRoutingTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val previous = mutableMapOf<String, Boolean?>()

    @After fun restoreOnlyGuidePreferences() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        previous.forEach { (key, value) ->
            if (value == null) PreferenceManager.clear(context, key)
            else PreferenceManager.setBoolean(context, key, value)
        }
    }

    private fun finalGuide(access: Boolean, weather: Boolean = false, custom: Boolean = false) {
        compose.waitUntil(30_000) { StartupCoordinator.isReady }
        val context = compose.activity
        check(context.packageName.endsWith(".notificationtest"))
        assumeTrue("Requires notification access = $access", MyNotificationListenerService.hasAccess(context) == access)
        val setup = (HomeGuideStep.entries.map { it.preferenceKey } + PreferenceManager.FEEDBACK_DIALOG)
            .associateWith { it != HomeGuideStep.INBOX.preferenceKey } +
            mapOf(PreferenceManager.SHOW_WEATHER_WIDGET to weather, PreferenceManager.CUSTOM_WIDGETS to custom,
                PreferenceManager.PENDING_WEATHER_OFFER to false)
        for ((key, enabled) in setup) {
            previous[key] = if (PreferenceManager.hasKey(context, key))
                PreferenceManager.getBoolean(context, key, false) else null
            PreferenceManager.setBoolean(context, key, enabled)
        }
        compose.activityRule.scenario.recreate()
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("home-inbox-guide").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }
        compose.onNodeWithTag("home-inbox-guide").assertIsDisplayed()
    }

    private fun swipeToInbox() {
        val context = compose.activity
        val density = compose.activity.resources.displayMetrics.density
        val search = compose.onNodeWithTag("home-search-button").fetchSemanticsNode().boundsInRoot
        val surface = compose.onNodeWithTag("home-gesture-surface").fetchSemanticsNode().boundsInRoot
        val origin = Offset(search.center.x - surface.left,
            search.center.y - surface.top - maxOf(40f * density, search.height / 2 + 12f * density) - 42f * density)
        compose.onNodeWithTag("home-gesture-surface").performTouchInput {
            down(origin)
            moveBy(Offset(0f, 120f * density), 200)
            moveBy(Offset(0f, -120f * density), 200)
            up()
        }
        compose.waitUntil(10_000) {
            PreferenceManager.getBoolean(context, HomeGuideStep.INBOX.preferenceKey, false)
        }
        waitForActivity("NotificationInboxActivity")
    }

    private fun shell(command: String) = InstrumentationRegistry.getInstrumentation().uiAutomation
        .executeShellCommand(command).use {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().readText()
        }

    private fun waitForActivity(name: String) {
        compose.waitUntil(15_000) { shell("dumpsys activity activities").lineSequence().any {
            ("mResumedActivity" in it || "topResumedActivity" in it) && name in it
        } }
    }

    private fun awaitPrompt() {
        compose.waitUntil(12_000) {
            compose.onAllNodesWithTag("notification-access-enable").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        compose.onNodeWithTag("notification-access-enable").assertIsDisplayed()
    }

    private fun awaitWeather() {
        waitForActivity("MainActivity")
        compose.waitUntil(12_000) {
            compose.onAllNodesWithTag("weather-setup-enable").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        compose.onNodeWithTag("notification-access-enable").assertDoesNotExist()
        compose.onNodeWithTag("weather-setup-enable").assertIsDisplayed()
    }

    private fun awaitInboxWithoutWeather() {
        waitForActivity("NotificationInboxActivity")
        compose.waitUntil(8_000) {
            compose.runOnUiThread {
                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .any { it is NotificationInboxActivity && it.hasWindowFocus() }
            }
        }
        compose.onNodeWithTag("notification-inbox-panel").assertIsDisplayed()
        compose.onNodeWithTag("notification-access-enable").assertDoesNotExist()
        compose.onNodeWithTag("weather-setup-enable").assertDoesNotExist()
    }

    private fun returnFromInboxToWeather() {
        awaitInboxWithoutWeather()
        back()
        awaitWeather()
    }

    private fun skipWeatherOnHome() {
        compose.onNodeWithTag("weather-setup-later").performClick()
        compose.onNodeWithTag("weather-setup-enable").assertDoesNotExist()
        assertWeatherDisabled()
    }

    private fun verifyCompleted() {
        waitForActivity("MainActivity")
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("home-gesture-surface").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }
        compose.onNodeWithTag("home-inbox-guide").assertDoesNotExist()
        compose.activityRule.scenario.recreate()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("home-gesture-surface").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }
        compose.onNodeWithTag("home-inbox-guide").assertDoesNotExist()
        compose.onNodeWithTag("notification-access-enable").assertDoesNotExist()
        compose.onNodeWithTag("weather-setup-enable").assertDoesNotExist()
    }

    private fun back() = InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)

    @Test fun guidedInboxWithAccessDefersWeatherUntilHome() {
        finalGuide(access = true)
        swipeToInbox()
        returnFromInboxToWeather()
        skipWeatherOnHome()
        verifyCompleted()
    }

    @Test fun guidedGestureOffersAccessInInboxAndLaterDoesNotRepeatOnHome() {
        finalGuide(access = false)
        swipeToInbox()
        awaitPrompt()
        compose.onNodeWithTag("notification-access-later").performClick()
        awaitInboxWithoutWeather()
        compose.onNodeWithTag("notification-connection-actions").assertIsDisplayed()
        back()
        awaitWeather()
        skipWeatherOnHome()
        verifyCompleted()
    }

    private fun assertWeatherDisabled() {
        check(!PreferenceManager.getBoolean(compose.activity, "show_weather_widget", false))
    }

    private fun addWeather() {
        awaitWeather()
        compose.onNodeWithTag("weather-setup-enable").performClick()
        waitForActivity("MainActivity")
        compose.waitUntil(12_000) {
            compose.onAllNodesWithTag("quick-widget-weather").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        compose.onNodeWithTag("quick-widget-weather").assertIsDisplayed()
        check(PreferenceManager.getBoolean(compose.activity, "show_weather_widget", false))
        verifyCompleted()
        compose.waitUntil(12_000) {
            compose.onAllNodesWithTag("quick-widget-weather").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        compose.onNodeWithTag("quick-widget-weather").assertIsDisplayed()
    }

    @Test fun laterOnHomeCanAddWeatherWithoutNotificationAccess() {
        finalGuide(access = false)
        awaitPrompt()
        compose.onNodeWithTag("notification-access-later").performClick()
        addWeather()
    }

    @Test fun returningByHomeIntentCanAddWeatherWithoutFinishingInboxWithBack() {
        finalGuide(access = true)
        val home = compose.activity
        swipeToInbox()
        awaitInboxWithoutWeather()
        // The isolated build has no HOME filter. Target its singleTask launcher explicitly.
        compose.runOnUiThread {
            home.startActivity(android.content.Intent(home, MainActivity::class.java)
                .setAction(android.content.Intent.ACTION_MAIN)
                .addCategory(android.content.Intent.CATEGORY_HOME)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        addWeather()
    }

    @Test fun grantingNotificationsAlsoOffersWeatherAfterReturningFromSettings() {
        finalGuide(access = false)
        val context = compose.activity
        val listener = android.content.ComponentName(context, MyNotificationListenerService::class.java)
            .flattenToString()
        val settings = android.content.Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        val target = checkNotNull(settings.resolveActivity(context.packageManager))
        swipeToInbox()
        awaitPrompt()
        compose.onNodeWithTag("notification-access-enable").performClick()
        waitForActivity(target.packageName + "/")
        try {
            shell("cmd notification allow_listener $listener")
            compose.waitUntil(10_000) { MyNotificationListenerService.hasAccess(context) }
            shell("input keyevent KEYCODE_BACK")
            returnFromInboxToWeather()
            skipWeatherOnHome()
            verifyCompleted()
        } finally {
            shell("cmd notification disallow_listener $listener")
        }
    }

    @Test fun addWeatherAfterReturningHomeRequestsMissingLocationPermission() {
        finalGuide(access = true)
        val context = compose.activity
        val tracker = WeatherLocationTracker(context)
        assumeTrue(tracker.access() == WeatherAccess.PermissionRequired)
        swipeToInbox()
        returnFromInboxToWeather()
        check(tracker.access() == WeatherAccess.PermissionRequired)
        compose.onNodeWithTag("weather-setup-enable").performClick()
        waitForActivity("GrantPermissionsActivity")
        // The activity can be resumed before its permission dialog is ready.
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val original = automation.serviceInfo
        try {
            automation.serviceInfo = automation.serviceInfo.apply {
                flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            }
            fun denyButton(node: android.view.accessibility.AccessibilityNodeInfo): Boolean {
                if (node.viewIdResourceName?.endsWith(":id/permission_deny_button") == true &&
                    node.isVisibleToUser && node.isEnabled) {
                    return node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
                }
                return (0 until node.childCount).any { node.getChild(it)?.let(::denyButton) == true }
            }
            compose.waitUntil(10_000) {
                val root = automation.rootInActiveWindow ?: return@waitUntil false
                val controller = root.packageName?.toString() ?: return@waitUntil false
                (controller.endsWith("permissioncontroller") || controller.endsWith("packageinstaller")) &&
                    denyButton(root)
            }
        } finally {
            automation.serviceInfo = original
        }
        waitForActivity("MainActivity")
        compose.waitUntil(12_000) { PreferenceManager.getBoolean(context, "show_weather_widget", false) }
        compose.onNodeWithTag("weather-setup-enable").assertDoesNotExist()
        val summary = context.getString(R.string.weather_widget_summary)
        compose.waitUntil(8_000) { compose.onAllNodesWithText(summary).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(summary).assertIsDisplayed()
        back()
        check(tracker.access() == WeatherAccess.PermissionRequired)
        verifyCompleted()
    }

    @Test fun weatherAlreadyPresentSkipsOffer() {
        finalGuide(access = false, weather = true)
        awaitPrompt()
        compose.onNodeWithTag("notification-access-later").performClick()
        compose.onNodeWithTag("weather-setup-enable").assertDoesNotExist()
        compose.onNodeWithTag("quick-widget-weather").assertIsDisplayed()
        verifyCompleted()
    }

    @Test fun customHomeDoesNotOfferHiddenWeather() {
        finalGuide(access = false, custom = true)
        awaitPrompt()
        compose.onNodeWithTag("notification-access-later").performClick()
        compose.onNodeWithTag("weather-setup-enable").assertDoesNotExist()
        assertWeatherDisabled()
        verifyCompleted()
    }

    @Test fun enableOpensSystemAccessAndReturningDoesNotRepeat() {
        finalGuide(access = false)
        val context = compose.activity
        val settings = android.content.Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        val target = checkNotNull(settings.resolveActivity(context.packageManager))
        awaitPrompt()
        compose.onNodeWithTag("notification-access-enable").performClick()
        waitForActivity(target.packageName + "/")
        shell("input keyevent KEYCODE_BACK")
        awaitWeather()
        back()
        assertWeatherDisabled()
        verifyCompleted()
    }

    @Test fun timeoutOffersAccessOnHomeAndBackFinishesOnboarding() {
        finalGuide(access = false)
        awaitPrompt()
        compose.onNodeWithTag("home-inbox-guide").assertDoesNotExist()
        back()
        awaitWeather()
        back()
        assertWeatherDisabled()
        verifyCompleted()
    }
}
