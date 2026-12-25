package com.jeerovan.comfer.spatial

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.MainActivity
import com.jeerovan.comfer.PreferenceManager
import com.jeerovan.comfer.StartupCoordinator
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Exercise the real Home sensor session with a synthetic scene in the isolated app. */
class SpatialTiltHomeTest {
    @Test fun savedSceneDisplaysAndReleasesAndReacquiresItsSensorOnHomeResume() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTilt") == "true" && Build.HARDWARE in setOf("ranchu", "goldfish"))
        verifyHomeResume(testReducedMotion = true)
    }

    @Test fun savedSceneResumesWithDeviceAnimationSettingsUnchanged() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("physicalTiltHome") == "true")
        verifyHomeResume(testReducedMotion = false)
    }

    private fun verifyHomeResume(testReducedMotion: Boolean) {
        val args = InstrumentationRegistry.getArguments()
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        assumeTrue(context.packageName.endsWith(".notificationtest"))
        val ui = inst.uiAutomation
        val uid = android.os.Process.myUid()
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command))
            .bufferedReader().use { it.readText().trim() }
        fun hasLease(): Boolean {
            val dump = shell("dumpsys sensorservice").substringBefore("Previous Registrations:")
            return dump.split("Connection Number:").drop(1).any {
                "| uid $uid |" in it && it.contains("Rotation Vector", ignoreCase = true) &&
                    ("status: active" in it || "Session Start:" in it)
            }
        }
        fun waitFor(label: String, condition: () -> Boolean) {
            val end = SystemClock.elapsedRealtime() + 15_000
            while (!condition()) {
                assertTrue(label, SystemClock.elapsedRealtime() < end)
                SystemClock.sleep(50)
            }
        }
        // The source is blue. Only the cached depth scene contains this magenta/green edge.
        fun marker(): Int? {
            val frame = ui.takeScreenshot() ?: return null
            try {
                val samples = (12..39 step 3).mapNotNull { row ->
                    val y = frame.height * row / 100
                    val pixels = IntArray(frame.width)
                    frame.getPixels(pixels, 0, frame.width, 0, y, frame.width, 1)
                    (frame.width / 3..2 * frame.width / 3 step 2).firstOrNull { x ->
                        val left = pixels[x - 5]
                        val right = pixels[x + 5]
                        Color.red(left) > Color.green(left) + 60 && Color.blue(left) > Color.green(left) + 60 &&
                            Color.green(right) > Color.red(right) + 60 && Color.green(right) > Color.blue(right) + 60
                    }
                }.sorted()
                return if (samples.size >= 3) samples[samples.size / 2] else null
            } finally { frame.recycle() }
        }
        runBlocking { withTimeout(30_000) { StartupCoordinator.awaitReady() } }
        val source = File(context.cacheDir, "tilt-home-source.png")
        val bitmap = Bitmap.createBitmap(96, 160, Bitmap.Config.ARGB_8888)
        fun save(file: File) = file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.eraseColor(Color.BLUE)
        save(source)
        val scene = File(context.noBackupFilesDir, "local-spatial/${sha256(source)}-$PIPELINE_VERSION")
        val staging = File(context.cacheDir, "tilt-home-depth-fixture")
        check(staging.mkdirs() || staging.isDirectory)
        try {
            for (y in 0 until bitmap.height) for (x in 0 until bitmap.width)
                bitmap.setPixel(x, y, if (x < bitmap.width / 2) Color.MAGENTA else Color.GREEN)
            save(File(staging, "background.png"))
        } finally { bitmap.recycle() }
        File(staging, "background.depth").writeText("1 1 1 1 1 1")
        File(staging, "ready").writeText("1")
        val root = requireNotNull(scene.parentFile)
        check(root.mkdirs() || root.isDirectory)
        // Publish a complete scene: normal startup maintenance discards incomplete directories.
        if (!scene.exists()) check(staging.renameTo(scene))
        val prefs = spatialPreferences(context)
        val wasSpatial = prefs.getBoolean(LOCAL_SPATIAL, false)
        val prefsToRestore = with(PreferenceManager) {
            listOf(AUTO_WALLPAPER, MONOCHROME, WALLPAPER_DIRECTORY, PREF_BACKGROUND_IMAGE,
                KEY_IMAGE_DATA, KEY_WALLPAPER_MOTION, WALLPAPER_GLASS_TINT, WALLPAPER_WIDGET_BACKDROP,
                WALLPAPER_LIGHT_BG, WALLPAPER_LIGHT_FG, WALLPAPER_DARK_BG, WALLPAPER_DARK_FG,
                WALLPAPER_TEXT_FG, WALLPAPER_TEXT_BG).associateWith { getString(context, it, null) }
        }
        fun verifyReturn() {
            shell("am start -W -a android.settings.SETTINGS")
            waitFor("A stopped Home must release its tilt sensor") { !hasLease() }
            shell("input keyevent KEYCODE_BACK")
            waitFor("Home must restore its 3D wallpaper and sensor") { hasLease() && marker() != null }
        }
        val originalScale = shell("settings get global animator_duration_scale")
        try {
            if (testReducedMotion) shell("settings put global animator_duration_scale 0")
            with(PreferenceManager) {
                setWallpaperDirectory(context, "content://com.android.externalstorage.documents/tree/primary%3APictures")
                setBackgroundImagePath(context, source.path)
                setImageDataString(context, """{"id":1,"imageUrl":"local-test-image"}""")
                setWallpaperMotion(context, false)
                setMonochrome(context, false)
                setAutoWallpapers(context, true)
            }
            check(prefs.edit().putBoolean(LOCAL_SPATIAL, true).commit())
            ActivityScenario.launch(MainActivity::class.java).use {
                if (!testReducedMotion) {
                    try {
                        waitFor("Visible Home must display a depth scene and register tilt") { hasLease() && marker() != null }
                        verifyReturn()
                    } finally {
                        // Stop continuous tilt draws before ActivityScenario waits for idle.
                        check(prefs.edit().putBoolean(LOCAL_SPATIAL, false).commit())
                    }
                    waitFor("Disabling tilt on Home must release the sensor") { !hasLease() }
                    return@use
                }
                try {
                    waitFor("Home displays the saved scene with reduced motion") { marker() != null }
                    assertFalse("Reduced motion keeps the sensor off", hasLease())
                    shell("settings put global animator_duration_scale 1")
                    waitFor("Enabling motion must acquire the tilt sensor on the visible Home") { hasLease() }
                    // An external emulator console can supply a physical turn for the pixel-level motion regression.
                    if (args.getString("driveTilt") == "true") {
                        val center = requireNotNull(marker())
                        Log.i("ComferTiltTest", "Ready for physical tilt")
                        var shifted = center
                        waitFor("The wallpaper edge must move under physical tilt") {
                            shifted = marker() ?: center
                            abs(shifted - center) >= 4
                        }
                        waitFor("The edge must return to center during stillness") { marker()?.let { abs(it - center) <= 2 } == true }
                        Log.i("ComferTiltTest", "Wallpaper pixels center=$center shifted=$shifted")
                    }
                    verifyReturn()
                } finally {
                    // ActivityScenario.close waits for an idle looper, even for a continuously drawing Home.
                    shell("settings put global animator_duration_scale 0")
                }
                waitFor("Reduced motion must release the sensor again") { !hasLease() }
            }
            waitFor("Closing Home must release its tilt sensor") { !hasLease() }
        } finally {
            if (testReducedMotion) {
                if (originalScale == "null") shell("settings delete global animator_duration_scale")
                else shell("settings put global animator_duration_scale $originalScale")
            }
            prefs.edit().putBoolean(LOCAL_SPATIAL, wasSpatial).commit()
            prefsToRestore.forEach { (key, value) -> PreferenceManager.setString(context, key, value) }
            source.delete()
            scene.deleteRecursively()
            staging.deleteRecursively()
        }
        assertEquals(originalScale, shell("settings get global animator_duration_scale"))
    }
}
