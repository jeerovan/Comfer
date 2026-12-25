package com.jeerovan.comfer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.jeerovan.comfer.utils.CommonUtil
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FlowerShapeTest {
    @Test fun repeatedClipsAreIndependentAcrossSizesAndDirections() {
        for (name in listOf("flower", "cloud")) {
            val shape = CommonUtil.getShapeFromString(name)
            for (size in listOf(Size(96f, 96f), Size(75f, 96f), Size(96f, 75f), Size(96f, 96f))) {
                fun outline(direction: LayoutDirection, density: Float) =
                    (shape.createOutline(size, direction, Density(density)) as Outline.Generic).path

                val cold = CommonUtil.getShapeFromString(name)
                    .createOutline(size, LayoutDirection.Ltr, Density(2f)) as Outline.Generic
                val expected = mask(cold.path)
                val first = outline(LayoutDirection.Ltr, 2f)
                val second = outline(LayoutDirection.Rtl, 3f)
                assertNotSame(first, second)
                assertTrue("$name resized $size", expected.sameAs(mask(first)))
                first.reset()
                assertTrue("$name shared path $size", expected.sameAs(mask(second)))
                assertTrue("$name mutated template $size",
                    expected.sameAs(mask(outline(LayoutDirection.Ltr, 2f))))
            }
        }
    }

    @Test fun cloudAndFlowerRetainDistinctSilhouettesAtTheSameSize() {
        fun render(name: String): Bitmap {
            val path = CommonUtil.getShapeFromString(name)
                .createOutline(Size(96f, 96f), LayoutDirection.Ltr, Density(2f)) as Outline.Generic
            assertFalse(path.path.isEmpty)
            return mask(path.path)
        }
        val cloud = render("cloud")
        val flower = render("flower")
        assertFalse(cloud.sameAs(flower))
        assertTrue(cloud.sameAs(render("cloud")))
    }

    private fun mask(path: Path) =
        Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888).also {
            Canvas(it).drawPath(path.asAndroidPath(), Paint(Paint.ANTI_ALIAS_FLAG))
        }
}
