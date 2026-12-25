package com.jeerovan.comfer

import android.content.ComponentName
import android.content.res.Resources
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.text.layoutDirection
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.notifications.HomeSetupSheet
import com.jeerovan.comfer.ui.theme.ComferTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.Locale

class NotificationAccessPromptTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun listenerIsIdentifiableByTheAppNameInAndroidSettings() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.packageManager
        val listener = ComponentName(context, MyNotificationListenerService::class.java)
        assertEquals(manager.getApplicationLabel(context.applicationInfo).toString(),
            manager.getServiceInfo(listener, 0).loadLabel(manager).toString())
    }

    @Test fun actionsRemainVisibleAcrossSystemAndPickerLanguages() {
        val system = Resources.getSystem().configuration.locales[0].language
        var original = ""
        ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
            scenario.onActivity { original = AppCompatDelegate.getApplicationLocales().toLanguageTags() }
        }
        try {
            changeTestLanguage("")
            val initial = verifySheet(system)
            for (language in listOf("en", "ar")) {
                selectLanguage(language)
                val bounds = verifySheet(language)
                if (system == language) assertEquals(initial, bounds)
            }
            changeTestLanguage("")
            assertEquals(initial, verifySheet(system))
        } finally {
            changeTestLanguage(original)
        }
    }

    private fun selectLanguage(language: String) {
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
            compose.onNodeWithTag("settings-list").performScrollToNode(hasTestTag("settings-category-language"))
            compose.onNodeWithTag("settings-category-language").performClick()
            val locale = Locale.forLanguageTag(language)
            val option = locale.getDisplayName(locale)
            compose.onNode(hasScrollToIndexAction() and hasAnyAncestor(isDialog()))
                .performScrollToNode(hasText(option))
            compose.onNodeWithText(option).performClick()
            compose.waitUntil(15_000) {
                var ready = false
                scenario.onActivity {
                    ready = AppCompatDelegate.getApplicationLocales().toLanguageTags() == language && it.hasWindowFocus()
                }
                ready
            }
        }
    }

    private fun verifySheet(language: String) = listOf(false, true).map { weather ->
        val tag = if (weather) "weather-setup" else "notification-access"
        ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
            var title = ""
            var body = ""
            var action = ""
            scenario.onActivity { activity ->
                assertEquals(language, activity.resources.configuration.locales[0].language)
                title = activity.getString(if (weather) R.string.weather_widget_title else R.string.notification_access_prompt_title)
                body = activity.getString(if (weather) R.string.weather_setup_body else R.string.notification_access_prompt_body)
                activity.setContent {
                    ComferTheme {
                        HomeSetupSheet(weather, onEnable = { action = "enable" }, onDismiss = { action = "later" })
                    }
                }
            }
            val heading = compose.onNodeWithTag("$tag-title")
            val explanation = compose.onNodeWithTag("$tag-body")
            val enable = compose.onNodeWithTag("$tag-enable")
            val later = compose.onNodeWithTag("$tag-later")
            heading.assertTextEquals(title).assertIsDisplayed()
            val expected = if (Locale.forLanguageTag(language).layoutDirection == 1)
                LayoutDirection.Rtl else LayoutDirection.Ltr
            assertEquals(expected, heading.fetchSemanticsNode().layoutInfo.layoutDirection)
            explanation.assertTextEquals(body).performScrollTo().assertIsDisplayed()
            val bounds = listOf(enable, later).map { node ->
                node.assertIsDisplayed().assertIsEnabled().assertHeightIsAtLeast(48.dp)
                val semantics = node.fetchSemanticsNode()
                val rect = semantics.boundsInRoot
                assertEquals(semantics.size.height.toFloat(), rect.height, 1f)
                assertEquals(semantics.size.width.toFloat(), rect.width, 1f)
                rect
            }
            assertTrue(explanation.fetchSemanticsNode().boundsInRoot.bottom <= bounds.first().top)
            assertTrue(bounds.first().bottom <= bounds.last().top)
            enable.performTouchInput { click() }
            compose.runOnIdle { assertEquals("enable", action) }
            later.performTouchInput { click() }
            compose.runOnIdle { assertEquals("later", action) }
            bounds
        }
    }
}
