package com.jeerovan.comfer

import android.app.WallpaperManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Opt in only on a disposable emulator: replaces that emulator's Home wallpaper. */
class DrawerSystemWallpaperTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun changingSystemWallpaperUpdatesVisibleAppTitlesAndReopeningReadsCurrentColor() {
        val args = InstrumentationRegistry.getArguments()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assumeTrue(args.getString("disposableWallpaper") == "true" &&
            (Build.VERSION.SDK_INT < 27 || Build.VERSION.SDK_INT >= 31) &&
            Build.HARDWARE in setOf("ranchu", "goldfish") && context.packageName.endsWith(".notificationtest"))
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText() }
        val pm = context.packageManager
        val labels = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.loadLabel(pm).toString() }.toSet()
        fun openDrawer() {
            val home = hasTestTag("home-gesture-surface")
            compose.waitUntil(30_000) { compose.onAllNodes(home).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(home).performTouchInput {
                swipe(Offset(width * .12f, height * .7f), Offset(width * .12f, height * .1f), 350)
            }
            compose.waitUntil(10_000) { compose.onAllNodes(home).fetchSemanticsNodes().isEmpty() }
        }
        fun closeDrawer() {
            compose.onRoot().performTouchInput {
                swipe(Offset(width * .12f, height * .2f), Offset(width * .12f, height * .8f), 350)
            }
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("home-gesture-surface").fetchSemanticsNodes().isNotEmpty()
            }
        }
        fun awaitTitle(expected: Color, selectedLabel: String? = null): String {
            var label = selectedLabel
            compose.waitUntil(20_000) {
                if (label == null) {
                    label = compose.onAllNodes(hasTextExactlyFrom(labels), useUnmergedTree = true)
                        .fetchSemanticsNodes().firstOrNull()?.config?.get(SemanticsProperties.Text)?.first()?.text
                }
                val name = label ?: return@waitUntil false
                val layouts = mutableListOf<TextLayoutResult>()
                compose.onAllNodesWithText(name, useUnmergedTree = true).onFirst()
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                layouts.firstOrNull()?.layoutInput?.style?.color == expected
            }
            return requireNotNull(label)
        }
        runBlocking { withTimeout(30_000) { StartupCoordinator.awaitReady() } }
        PreferenceManager.setAppDrawerLayout(context, "horizontal")
        PreferenceManager.setAutoWallpapers(context, false)
        PreferenceManager.setMonochrome(context, false)
        PreferenceManager.setBoolean(context, "show_app_titles", true)
        PreferenceManager.setBoolean(context, "widget_glass_effect", false)
        if (Build.VERSION.SDK_INT >= 31) setWallpaper(context, android.graphics.Color.WHITE)
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(30_000) { compose.onAllNodesWithTag("home-gesture-surface").fetchSemanticsNodes().isNotEmpty() }
            val trace = args.getString("wallpaperBinderTrace") == "true"
            if (trace) shell("am trace-ipc start")
            try {
                openDrawer()
                if (Build.VERSION.SDK_INT < 27) {
                    val title = awaitTitle(Color.White)
                    closeDrawer()
                    openDrawer()
                    awaitTitle(Color.White, title)
                    closeDrawer()
                    return@use
                }
                val title = awaitTitle(Color.Black)
                setWallpaper(context, android.graphics.Color.BLACK)
                awaitTitle(Color.White, title)
                closeDrawer()
                setWallpaper(context, android.graphics.Color.WHITE)
                openDrawer()
                awaitTitle(Color.Black, title)
                closeDrawer()
            } finally {
                if (trace) shell("am trace-ipc stop --dump-file /data/local/tmp/comfer-drawer-wallpaper-ipc.txt")
            }
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 31)
    fun realHomeGlassDateChangesTintAndRefreshesWhenResumed() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableWallpaper") == "true" &&
            Build.HARDWARE in setOf("ranchu", "goldfish") && context.packageName.endsWith(".notificationtest"))
        runBlocking { withTimeout(30_000) { StartupCoordinator.awaitReady() } }
        PreferenceManager.setCustomWidgets(context, false)
        PreferenceManager.setAutoWallpapers(context, false)
        PreferenceManager.setMonochrome(context, false)
        PreferenceManager.setBoolean(context, "widget_glass_effect", true)
        PreferenceManager.setInt(context, "date_layout_id", 1)
        PreferenceManager.setInt(context, "date_font_alpha", 100)
        val manager = WallpaperManager.getInstance(context)
        val palette = SettingsUiState(widgetGlassEffect = true, autoWallpapers = false, monochrome = false)
        fun awaitDateTint(expectRed: Boolean) {
            val date = java.text.SimpleDateFormat("EEE MMM d", context.resources.configuration.locales[0])
                .format(java.util.Date())
            compose.waitUntil(20_000) {
                val swatch = manager.getWallpaperColors(WallpaperManager.FLAG_SYSTEM)?.primaryColor
                    ?: return@waitUntil false
                val background = Color(swatch.toArgb())
                if (expectRed && background.red < background.green + .3f ||
                    !expectRed && background.green < background.red + .3f) return@waitUntil false
                val tint = widgetGlassColor(palette, Color.White, background)
                val fill = Brush.verticalGradient(*widgetGlassStops(tint))
                val nodes = compose.onAllNodesWithText(date, useUnmergedTree = true)
                if (nodes.fetchSemanticsNodes().isEmpty()) return@waitUntil false
                val layouts = mutableListOf<TextLayoutResult>()
                nodes.onFirst().performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                layouts.firstOrNull()?.layoutInput?.style?.brush == fill
            }
        }
        setWallpaper(context, android.graphics.Color.RED)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitDateTint(expectRed = true)
            setWallpaper(context, android.graphics.Color.GREEN)
            awaitDateTint(expectRed = false)
            scenario.moveToState(Lifecycle.State.CREATED)
            setWallpaper(context, android.graphics.Color.RED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            awaitDateTint(expectRed = true)
        }
    }

    private fun setWallpaper(context: Context, argb: Int) {
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(argb)
            WallpaperManager.getInstance(context).setBitmap(bitmap, null, false, WallpaperManager.FLAG_SYSTEM)
        } finally { bitmap.recycle() }
    }

    private fun hasTextExactlyFrom(labels: Set<String>) = SemanticsMatcher("visible app label") { node ->
        node.config.getOrElseNullable(SemanticsProperties.Text) { null }?.any { it.text in labels } == true &&
            node.config.contains(SemanticsActions.GetTextLayoutResult)
    }
}
