package com.jeerovan.comfer

import android.content.Intent
import android.content.IntentFilter
import android.os.ParcelFileDescriptor
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class PatternAppGestureTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun circleAndCornersOpenTheirAssignedAppOnce() {
        val context = instrumentation.targetContext
        val target = "com.android.settings"
        val patterns = listOf("Center", "TopRight", "TopLeft", "BottomRight", "BottomLeft")
        compose.waitUntil(30_000) { StartupCoordinator.isReady }
        val original = patterns.associateWith { PreferenceManager.getString(context, "Pattern_$it", null) }
        val monitor = instrumentation.addMonitor(IntentFilter(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            addCategory(Intent.CATEGORY_INFO)
        }, null, false)
        try {
            val model = compose.runOnIdle { ViewModelProvider(compose.activity)[SettingsViewModel::class.java] }
            for ((index, pattern) in patterns.withIndex()) {
                if (index == 0) {
                    patterns.filter { it != pattern }.forEach { model.setPatternApp(it, "") }
                } else {
                    model.setPatternApp(patterns[index - 1], "")
                }
                model.setPatternApp(pattern, target)
                compose.waitUntil(30_000) {
                    compose.onAllNodesWithTag("home-gesture-surface").fetchSemanticsNodes().isNotEmpty() &&
                        patterns.all { id ->
                            val expected = if (id == pattern) target else null
                            model.uiState.value.patternApps[id]?.packageName == expected
                        }
                }
                val density = context.resources.displayMetrics.density
                compose.onNodeWithTag("home-gesture-surface").performTouchInput {
                    val origin = Offset(width * .38f, height * .44f)
                    if (pattern == "Center") {
                        val radius = 60f * density
                        down(origin + Offset(radius, 0f))
                        for (step in 1..36) {
                            val angle = step * 2 * PI / 36
                            moveTo(origin + Offset(cos(angle).toFloat(), sin(angle).toFloat()) * radius, 10)
                        }
                    } else {
                        val dx = if (pattern.endsWith("Right")) 1f else -1f
                        val dy = if (pattern.startsWith("Top")) 1f else -1f
                        down(origin)
                        for (point in listOf(Offset(2f, 55f), Offset(10f, 78f), Offset(30f, 96f), Offset(105f, 102f))) {
                            moveTo(origin + Offset(point.x * dx, point.y * dy) * density, 45)
                        }
                    }
                    up()
                }
                compose.waitUntil(10_000) { resumed("com.android.settings/") }
                assertEquals("launches after $pattern", index + 1, monitor.hits)
                // The isolated test flavor cannot handle the system Home intent.
                shell("am start -W --activity-reorder-to-front -n " + context.packageName + "/com.jeerovan.comfer.MainActivity")
                compose.waitUntil(10_000) { resumed(context.packageName + "/") }
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            original.forEach { (id, value) -> PreferenceManager.setString(context, "Pattern_$id", value) }
            runBlocking {
                withTimeout(5_000) {
                    context.settingsDataStore.data.first { saved ->
                        original.all { (id, value) -> saved[stringPreferencesKey("Pattern_$id")] == value }
                    }
                }
            }
        }
    }

    private fun resumed(component: String) = shell("dumpsys activity activities").lineSequence().any {
        ("mResumedActivity" in it || "topResumedActivity" in it) && component in it
    }

    private fun shell(command: String): String {
        val output = instrumentation.uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(output).bufferedReader().use { it.readText() }
    }
}
