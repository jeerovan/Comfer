package com.jeerovan.comfer

import android.content.res.Configuration
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.app.LocaleManagerCompat
import androidx.core.text.layoutDirection
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.Locale

/** Run under English and Arabic system settings. The provider result alone is synthetic. */
class ContactSearchLocaleTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun emptyAndUnavailableFitWithSystemAndPickerLanguages() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val system = requireNotNull(LocaleManagerCompat.getSystemLocales(instrumentation.targetContext)[0])
        val original = ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
            var tags = ""
            scenario.onActivity { tags = AppCompatDelegate.getApplicationLocales().toLanguageTags() }
            tags
        }
        val opposite = if (system.language == "ar") "en" else "ar"
        try {
            changeTestLanguage("")
            val inherited = capture(system.language)
            selectLanguage(system.language)
            assertEquals(inherited, capture(system.language))
            selectLanguage(opposite)
            capture(opposite)
            changeTestLanguage("")
            assertEquals(inherited, capture(system.language))
        } finally {
            changeTestLanguage(original)
        }
    }

    private fun selectLanguage(language: String) {
        val locale = Locale.forLanguageTag(language)
        val name = locale.getDisplayName(locale)
        var selected = ""
        ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    LocaleSelectionDialog({}, { selected = it.toLanguageTag() })
                }
            }
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(name))
            compose.onNodeWithText(name).performClick()
            compose.runOnIdle { assertEquals(language, selected) }
        }
        changeTestLanguage(selected)
    }

    private fun capture(language: String): List<Rect> {
        val state = mutableStateOf<ContactsUiState>(ContactsUiState.Loaded(emptyList()))
        val bounds = mutableListOf<Rect>()
        val rtl = Locale.forLanguageTag(language).layoutDirection == android.view.View.LAYOUT_DIRECTION_RTL
        var actualDirection: LayoutDirection? = null
        lateinit var config: Configuration
        lateinit var labels: List<String>
        ActivityScenario.launch(GuideActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                config = activity.resources.configuration
                assertEquals(language, config.locales[0].language)
                labels = listOf(R.string.contacts, R.string.contacts_empty,
                    R.string.contacts_unavailable, R.string.applications).map { activity.getString(it) }
                val settings = ViewModelProvider(activity)[SettingsViewModel::class.java]
                activity.setContent {
                    val direction = LocalLayoutDirection.current
                    SideEffect { actualDirection = direction }
                    MaterialTheme {
                        SearchListOverlay(emptyList(), emptyList(), state.value, {}, {}, settings, true) {}
                    }
                }
            }
            compose.onNodeWithText(labels.first()).assertIsDisplayed().performClick()
            compose.waitForIdle()
            assertEquals(if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr, actualDirection)
            val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
            for (index in 1..2) {
                if (index == 2) compose.runOnIdle { state.value = ContactsUiState.Unavailable }
                val node = compose.onNodeWithText(labels[index]).assertIsDisplayed()
                val layouts = mutableListOf<TextLayoutResult>()
                node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val text = layouts.single()
                assertFalse(
                    "$language message $index overflow, root=$root box=${node.fetchSemanticsNode().boundsInRoot} " +
                        "size=${text.size} lines=${text.lineCount} width=${text.didOverflowWidth} " +
                        "height=${text.didOverflowHeight} paragraph=${text.multiParagraph.width}x${text.multiParagraph.height}",
                    text.hasVisualOverflow,
                )
                val box = node.fetchSemanticsNode().boundsInRoot
                assertEquals(box, box.intersect(root))
                val tab = compose.onNodeWithText(labels.first()).fetchSemanticsNode().boundsInRoot
                assertTrue(box.top > tab.bottom)
                if (config.orientation == Configuration.ORIENTATION_LANDSCAPE) {
                    assertTrue(if (rtl) box.center.x > root.center.x else box.center.x < root.center.x)
                } else {
                    assertEquals(root.center.x, box.center.x, 2f)
                }
                bounds += box
                compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertDoesNotExist()
            }
            compose.onNodeWithText(labels.last()).performClick()
            compose.onNodeWithText(labels[2]).assertDoesNotExist()
        }
        return bounds
    }
}
