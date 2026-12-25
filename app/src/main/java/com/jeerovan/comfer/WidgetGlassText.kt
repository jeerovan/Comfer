package com.jeerovan.comfer

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

internal val SettingsUiState.widgetBackdrop: Color?
    get() = if (autoWallpapers && !monochrome)
        (themedColors?.widgetBackdrop ?: themedColors?.glassTint)?.let { Color(it) }?.takeIf { it.alpha > 0f }
    else null

private fun legible(ink: Color, backgroundLight: Float, minimum: Float = 4.5f): Boolean {
    val light = ink.luminance()
    return (maxOf(light, backgroundLight) + .05f) / (minOf(light, backgroundLight) + .05f) >= minimum
}

/** Keep the chosen hue when possible. The wallpaper supplies a brightness reference only. */
private fun readableInk(color: Color, backdrop: Color): Color {
    val light = backdrop.luminance()
    if (legible(color, light)) return color
    val anchor = contrastingTitleColor(backdrop)
    // For light lettering on a dark photo, leave room for brighter patches
    // crossing the glyph. Only adjust a swatch that already needs correction.
    val target = if (anchor == Color.White) 7f else 4.5f
    val opaque = color.copy(alpha = 1f)
    for (step in 1..19) {
        val candidate = lerp(opaque, anchor, step / 20f)
        if (legible(candidate, light, target)) return candidate.copy(alpha = color.alpha)
    }
    return anchor.copy(alpha = color.alpha)
}

/** Automatic Home widgets share one ink decision, independent of the finish. */
internal fun widgetGlassColor(settings: SettingsUiState, base: Color, systemBackground: Color? = null): Color {
    if (settings.monochrome) return base
    if (settings.autoWallpapers) {
        val backdrop = settings.widgetBackdrop ?: return base
        return if (settings.showThemedText) readableInk(base, backdrop)
        else contrastingTitleColor(backdrop).copy(alpha = base.alpha)
    }
    if (!settings.widgetGlassEffect || systemBackground == null || systemBackground.alpha == 0f) return base
    return readableInk(base, systemBackground)
}

@Composable
internal fun rememberWidgetInk(settings: SettingsUiState, base: Color, systemBackground: Color?) =
    remember(settings, base, systemBackground) { widgetGlassColor(settings, base, systemBackground) }

enum class WidgetGlassFinish(val transparency: Float, val minimumContrast: Float) {
    Clock(.18f, 3f), Date(.10f, 4.5f), Detail(.07f, 4.5f), Symbol(.02f, 4.5f)
}

/** Static bevel with a translucent center. Compute once per palette, never per frame. */
internal fun widgetGlassStops(
    color: Color,
    rim: Boolean = false,
    finish: WidgetGlassFinish = WidgetGlassFinish.Date,
    backdrop: Color? = null,
): Array<Pair<Float, Color>> {
    val body = color.copy(alpha = 1f)
    if (rim) {
        fun tint(white: Float, opacity: Float) =
            lerp(body, Color.White, white).copy(alpha = color.alpha * opacity)
        return arrayOf(
            0f to tint(.65f, 1f), .42f to tint(.3f, .94f),
            .55f to tint(0f, .86f), 1f to tint(.4f, .96f),
        )
    }

    // Check the composite against the saved upper wallpaper sample before
    // applying the user's own opacity. Fall back to the same solid ink.
    val light = backdrop?.luminance()
    fun surface(white: Float, transparency: Float): Color {
        var strength = 1f
        repeat(3) {
            val alpha = 1f - transparency * strength
            val lit = lerp(body, Color.White, white * strength).copy(alpha = alpha)
            if (backdrop == null || light == null ||
                legible(lit.compositeOver(backdrop), light, finish.minimumContrast)) {
                return lit.copy(alpha = color.alpha * alpha)
            }
            strength *= .5f
        }
        return color
    }

    val center = surface(0f, finish.transparency)
    return arrayOf(
        0f to surface(.32f, 0f), .21f to surface(.12f, 0f), .26f to color, .32f to color,
        .39f to center, .61f to center,
        .70f to color, .80f to color, 1f to surface(.16f, 0f),
    )
}

// Both neutral and themed ink need the same protection against the photo.
internal val SettingsUiState.glassTextBackground: Color?
    get() = if (widgetGlassEffect) widgetBackdrop else null

/** Lighting shared by Compose text and native glyph painting. */
internal class GlassTextColors(
    tint: Color,
    background: Color?,
    finish: WidgetGlassFinish = WidgetGlassFinish.Date,
) {
    val hasContour = background != null
    val ink: Color
    val fill: Array<Pair<Float, Color>>
    val rim: Array<Pair<Float, Color>>

    init {
        val backdrop = background?.copy(alpha = 1f)
        ink = if (backdrop == null) tint else readableInk(tint, backdrop)
        fill = widgetGlassStops(ink, finish = finish, backdrop = backdrop)
        if (backdrop == null) {
            rim = widgetGlassStops(ink, rim = true)
        } else {
            // A cloud or shadow can match the ink even when the overall
            // background contrasts. Use the existing rim pass for separation.
            val edge = contrastingTitleColor(ink)
            fun contour(opacity: Float) = edge.copy(alpha = tint.alpha * opacity)
            rim = arrayOf(
                0f to contour(.94f), .42f to contour(.88f),
                .55f to contour(.84f), 1f to contour(1f),
            )
        }
    }
}

@Composable
internal fun WidgetGlassText(text: String, colors: GlassTextColors, style: TextStyle) {
    val fill = remember(colors) { Brush.verticalGradient(*colors.fill) }
    val rim = remember(colors) { Brush.verticalGradient(*colors.rim) }
    val stroke = with(LocalDensity.current) { (if (colors.hasContour) 1.3.dp else .65.dp).toPx() }
    // Keep layout/semantics at zero opacity without sending transparent gradients to the GPU.
    Box(Modifier.drawWithContent { if (colors.ink.alpha > 0f) drawContent() }) {
        // The shadow follows the edge so it cannot plug the clear center.
        Text(text, style = style.copy(brush = fill, shadow = null))
        // Place the contour behind thin strokes so it cannot paint over the letters.
        Text(text, modifier = Modifier.zIndex(-1f).clearAndSetSemantics {},
            style = style.copy(brush = rim, drawStyle = Stroke(stroke)))
    }
}
