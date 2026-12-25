package com.jeerovan.comfer.notifications

import android.graphics.Bitmap
import android.graphics.Paint
import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.size
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.jeerovan.comfer.GlassTextColors
import com.jeerovan.comfer.contrastingTitleColor
import com.jeerovan.comfer.WidgetGlassFinish

internal fun notificationIconShadowColor(color: Color) =
    if (color.luminance() > .45f) Color.Black.copy(alpha = .85f) else Color.White.copy(alpha = .85f)

/** Bake a silhouette shadow once per icon/color/size, including on pre-Android-12 devices. */
@Composable
internal fun NotificationContrastIcon(
    painter: Painter, iconSize: Dp, color: Color, glass: Boolean = false, backdrop: Color? = null,
) {
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val bitmap = remember(painter, iconSize, color, density, direction, glass, backdrop) {
        renderNotificationContrastIcon(painter, iconSize, color, density, direction, glass, backdrop).asImageBitmap()
    }

    Image(bitmap, contentDescription = null, modifier = Modifier.size(iconSize + 8.dp))
}

internal fun renderNotificationContrastIcon(
    painter: Painter, iconSize: Dp, color: Color,
    density: androidx.compose.ui.unit.Density, direction: androidx.compose.ui.unit.LayoutDirection,
    glass: Boolean = false, backdrop: Color? = null,
): Bitmap {
    val size = with(density) { iconSize.roundToPx() }.coerceAtLeast(1)
    val padding = with(density) { 4.dp.roundToPx() }.coerceAtLeast(1)
    val icon = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    CanvasDrawScope().draw(density, direction, Canvas(icon.asImageBitmap()), Size(size.toFloat(), size.toFloat())) {
        with(painter) { draw(this@draw.size) }
    }

    // Rendering contract for future changes:
    // - Inspect the original pixels BEFORE any tint/gradient. A posted smallIcon can be
    //   opaque, adaptive, or multicolor; its Android Icon type does not prove tint safety.
    // - Recolor only single-RGB glyphs, whose detail is encoded entirely in alpha.
    //   Multiple visible colors (including black/white) are artwork: keep their RGB.
    // - Never blanket-tint artwork or apply the glass SRC_IN gradient to it. Both erase
    //   the logo against its background, leaving the white circle/square seen before.
    // - Keep opacity and silhouette shadows on BOTH paths. Changes here must retain the
    //   opaque/adaptive artwork, glass, opacity and posted-icon-update regressions.
    val tintable = icon.hasSingleVisibleColor()
    android.graphics.Canvas(icon).drawColor(
        if (tintable) color.toArgb() else Color.White.copy(alpha = color.alpha).toArgb(),
        if (tintable) android.graphics.PorterDuff.Mode.SRC_IN else android.graphics.PorterDuff.Mode.DST_IN,
    )
    val result = Bitmap.createBitmap(size + padding * 2, size + padding * 2, Bitmap.Config.ARGB_8888)
    val offset = IntArray(2)
    // A multicolour logo can be almost the same colour as the sky. Separate
    // its silhouette from the photo without painting over any of its detail.
    val outline = if (!tintable && backdrop != null) contrastingTitleColor(backdrop)
        else notificationIconShadowColor(color)
    val shadow = icon.extractAlpha(Paint(Paint.ANTI_ALIAS_FLAG).apply {
        val radius = if (backdrop == null) 1.5f else 1f
        maskFilter = android.graphics.BlurMaskFilter(radius * density.density, android.graphics.BlurMaskFilter.Blur.NORMAL)
    }, offset)
    val canvas = android.graphics.Canvas(result)
    canvas.drawBitmap(shadow, padding + offset[0].toFloat(), padding + offset[1] + .75f * density.density,
        Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = outline.toArgb() })
    if (glass && tintable) {
        // Shade only the cached glyph; its alpha already includes user opacity.
        val opaque = color.copy(alpha = 1f)
        val stops = GlassTextColors(opaque, backdrop, WidgetGlassFinish.Symbol).fill
        android.graphics.Canvas(icon).drawRect(0f, 0f, size.toFloat(), size.toFloat(),
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = android.graphics.LinearGradient(0f, 0f, 0f, size.toFloat(),
                    stops.map { it.second.toArgb() }.toIntArray(), stops.map { it.first }.toFloatArray(),
                    android.graphics.Shader.TileMode.CLAMP)
                xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC_IN)
            })
    }
    canvas.drawBitmap(icon, padding.toFloat(), padding.toFloat(), Paint(Paint.ANTI_ALIAS_FLAG))
    shadow.recycle()
    icon.recycle()
    return result
}

/** Conservative: color variation must survive, even on grayscale or transparent artwork. */
private fun Bitmap.hasSingleVisibleColor(): Boolean {
    val pixels = IntArray(width * height)
    getPixels(pixels, 0, width, 0, 0, width, height)
    // Skia rounding at antialiased and overlapping edges can move each
    // premultiplied channel by one unit, even inside an opaque glyph.
    val opaque = pixels.firstOrNull { it ushr 24 == 255 }
    val reference = opaque ?: pixels.firstOrNull { it ushr 24 != 0 } ?: return true
    for (pixel in pixels) {
        val alpha = pixel ushr 24
        if (alpha == 0 || ((pixel xor reference) and 0xffffff) == 0) continue
        if (opaque == null) return false
        for (shift in 0..16 step 8) {
            val channel = ((pixel ushr shift) and 255) * alpha
            val expected = ((reference ushr shift) and 255) * alpha
            if (kotlin.math.abs((channel + 127) / 255 - (expected + 127) / 255) > 1) return false
        }
    }
    return true
}
