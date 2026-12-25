package com.jeerovan.comfer.spatial

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class DepthMeshRenderTest {
    @Test fun extremeTiltRendersWithoutTransparentEdges() {
        val context = InstrumentationRegistry.getInstrumentation().context
        for (scene in 1..2) {
            val texture = context.assets.open("spatial/wallpaper-$scene.jpg").use { BitmapFactory.decodeStream(it)!! }
            val mesh = context.assets.open("spatial/wallpaper-$scene.depth").bufferedReader().use { DepthMesh.parse(it.readText()) }
            try {
                for ((w, h) in listOf(380 to 822, 822 to 380, 400 to 400)) {
                    val output = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(output)
                    try {
                        for (x in listOf(-1f, 1f)) for (y in listOf(-1f, 1f)) {
                            for (orbit in listOf(null, x * 0.08f to y * 0.08f)) {
                                output.eraseColor(Color.TRANSPARENT)
                                val points = mesh.project(w.toFloat(), h.toFloat(),
                                    texture.width, texture.height, x, y, orbit)
                                canvas.drawBitmapMesh(texture, mesh.columns, mesh.rows,
                                    points, 0, null, 0, Paint(Paint.FILTER_BITMAP_FLAG))
                                for (edgeX in listOf(0, w - 1)) for (edgeY in 0 until h) {
                                    assertEquals(255, Color.alpha(output.getPixel(edgeX, edgeY)))
                                }
                                for (edgeY in listOf(0, h - 1)) for (edgeX in 0 until w) {
                                    assertEquals(255, Color.alpha(output.getPixel(edgeX, edgeY)))
                                }
                            }
                        }
                    } finally { output.recycle() }
                }
            } finally { texture.recycle() }
        }
    }
}
