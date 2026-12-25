package com.jeerovan.comfer.spatial

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.jeerovan.comfer.AnimatedBackground
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class WallpaperFramingTest {
    @get:Rule val compose = createComposeRule()

    @Test fun loadingPhotoKeepsTheExpectedFramingInBothDirections() {
        // The white band fills the middle half. At orbit time zero only X moves,
        // so both Y boundaries independently measure centered zoom in all modes.
        val source = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.BLUE)
        android.graphics.Canvas(source).drawRect(0f, 64f, 256f, 192f,
            android.graphics.Paint().apply { color = Color.WHITE })
        var locale by mutableStateOf("en")
        var spatial by mutableStateOf(false)
        var motion by mutableStateOf(false)
        var direction: LayoutDirection? = null
        compose.setContent {
            SpatialTestLocale(locale) {
                val current = LocalLayoutDirection.current
                SideEffect { direction = current }
                Box(Modifier.size(144.dp).testTag("frame")) {
                    AnimatedBackground(source, 0, motion, 256f, 256f,
                        externalOrbit = remember { mutableDoubleStateOf(0.0) }, spatialOverscan = spatial)
                }
            }
        }
        fun capture() = compose.onNodeWithTag("frame").captureToImage().asAndroidBitmap()
        for (tag in listOf("en", "ar")) {
            compose.runOnIdle { locale = tag }
            for ((tilt, orbit, zoom) in listOf(
                Triple(false, false, 1f), Triple(false, true, 1.20f),
                Triple(true, true, 1.24f), Triple(true, false, 1.06f),
            )) {
                compose.runOnIdle { spatial = tilt; motion = orbit }
                compose.waitUntil(10_000) {
                    val image = capture()
                    image.getPixel(image.width / 2, image.height / 2) == Color.WHITE &&
                        image.getPixel(image.width / 2, 0) == Color.BLUE
                }
                assertEquals(if (tag == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr, direction)
                val image = capture()
                val band = (0 until image.height).filter {
                    Color.red(image.getPixel(image.width / 2, it)) >= 128
                }
                val label = "locale=$tag 3D=$tilt motion=$orbit"
                assertEquals("Top $label", image.height * (0.5f - zoom / 4), band.first().toFloat(), 1.5f)
                assertEquals("Bottom $label", image.height * (0.5f + zoom / 4), band.last() + 1f, 1.5f)
            }
        }
    }
}
