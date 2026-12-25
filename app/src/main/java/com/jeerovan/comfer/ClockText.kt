package com.jeerovan.comfer

import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Shader
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.resolveAsTypeface
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.cos
import kotlin.math.sin

internal data class ClockLinePlan(
    val paint: Paint, val geometry: ClockLineGeometry, val inkTop: Float, val inkBottom: Float,
) {
    val stretchHeight get() = (inkBottom - inkTop).coerceAtLeast(0f)
}

@Composable
internal fun rememberClockTextMeasurer(): TextMeasurer =
    // Two clock rows can use ten localized numerals at different sizes, plus a colon.
    // The default eight-entry cache evicts still-useful paragraphs between minute ticks.
    // Keep this bounded and composition-owned; TextMeasurer handles font/config changes.
    rememberTextMeasurer(cacheSize = 32)

/** One font and size per clock row. Keep only the current numeral set and separators. */
internal class ClockLineMeasurer(private val paint: Paint) {
    private data class Ink(val bounds: Rect, val width: Float)
    private var metrics = emptyMap<String, Ink>()

    fun measure(text: String, density: Float, radius: Float, angle: Float): ClockLinePlan {
        val characters = text.codePoints().toArray().map { String(Character.toChars(it)) }
        val digits = characters.map { it.codePointAt(0) }.filter(Character::isDigit)
            .map { it - Character.digit(it, 10) }.distinct()
            .flatMap { zero -> (0..9).map { String(Character.toChars(zero + it)) } }
        val samples = (digits + characters.filterNot { it.isBlank() }).toSet()
        if (metrics.keys != samples) {
            metrics = samples.associateWith { value ->
                val bounds = Rect().also { paint.getTextBounds(value, 0, value.length, it) }
                Ink(bounds, max(paint.measureText(value), bounds.width().toFloat()))
            }
        }
        val digitWidth = digits.maxOfOrNull { metrics.getValue(it).width } ?: 0f
        val cells = characters.map { char ->
            if (char.isBlank()) ClockGlyphCell(char, paint.textSize * .22f, 0f)
            else {
                val ink = metrics.getValue(char)
                ClockGlyphCell(char, if (Character.isDigit(char.codePointAt(0))) digitWidth
                    else ink.width, ink.bounds.exactCenterX())
            }
        }
        val ascent = metrics.values.minOfOrNull { it.bounds.top.toFloat() } ?: paint.fontMetrics.ascent
        val descent = metrics.values.maxOfOrNull { it.bounds.bottom.toFloat() } ?: paint.fontMetrics.descent
        // Reserve room for the glass rim as well as at least one dp of visible separation.
        val gap = max(density, paint.textSize * .04f) + density
        val geometry = clockLineGeometry(cells, ascent, descent, gap, radius, angle)
        val visible = geometry.glyphs.map { glyph ->
            val b = metrics.getValue(glyph.cell.text).bounds
            clockGlyphBounds(glyph.copy(cell = glyph.cell.copy(width = b.width().toFloat())), b.top.toFloat(), b.bottom.toFloat())
        }
        // Drawing mutates shader, stroke and shadow. Keep the measurement paint pristine.
        return ClockLinePlan(Paint(paint), geometry, visible.minOfOrNull { it.top } ?: 0f,
            visible.maxOfOrNull { it.bottom } ?: geometry.height)
    }
}

/** Mutable shader transforms belong to a single clock line. The canvas applies
 * fitting and stretching outside the original font coordinates. */
private class ClockGlass(line: ClockLinePlan, angle: Float, colors: GlassTextColors) {
    val matrix = Matrix()
    val fill: Shader
    val rim: Shader

    init {
        val radians = Math.toRadians(angle.toDouble())
        val sine = sin(radians).toFloat()
        val cosine = cos(radians).toFloat()
        val metrics = line.paint.fontMetrics
        val geometry = line.geometry
        fun shader(stops: Array<Pair<Float, Color>>) = LinearGradient(
            geometry.originX - metrics.ascent * sine, geometry.originY + metrics.ascent * cosine,
            geometry.originX - metrics.descent * sine, geometry.originY + metrics.descent * cosine,
            IntArray(stops.size) { stops[it].second.toArgb() },
            FloatArray(stops.size) { stops[it].first }, Shader.TileMode.CLAMP)
        fill = shader(colors.fill)
        rim = shader(colors.rim)
    }
}

@Composable
internal fun ClockText(
    time: String, layoutId: Int, fontSize: TextUnit, color: Color,
    fontWeight: FontWeight = FontWeight.Normal, fontFamily: FontFamily = FontFamily.Default,
    angle: Float = 0f, radius: Float = 0f, shadowColor: Color = Color.Transparent,
    glass: Boolean = false,
    semanticText: String = time,
    heightScale: Float = 1f,
    glassBackground: Color? = null,
) {
    val density = LocalDensity.current
    val resolver = LocalFontFamilyResolver.current
    val typeface = remember(resolver, fontFamily, fontWeight) {
        resolver.resolveAsTypeface(fontFamily, fontWeight, FontStyle.Normal)
    }.value
    val fontPx = with(density) { fontSize.toPx() }.coerceAtLeast(1f)
    val stretch = widgetHeightScale(heightScale)
    val reportStretchHeight = LocalWidgetStretchHeight.current
    val measuredColonGap = remember(fontPx, typeface, fontWeight) {
        // Only a stretched colon needs its glyph outline. Constraints can change
        // the applied stretch at draw time, even when the requested height is fixed.
        lazy {
            measureColonGap(Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.typeface = typeface
                textSize = fontPx
                isFakeBoldText = fontWeight.weight >= FontWeight.Bold.weight && !typeface.isBold
            })
        }
    }
    val locales = LocalConfiguration.current.locales
    val measurers = remember(layoutId, fontPx, typeface, fontWeight, density, locales) {
        List(if (layoutId == 3) 2 else 1) { row ->
            ClockLineMeasurer(Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.typeface = typeface
                textSize = if (row == 0) fontPx else fontPx * CLOCK_MINUTE_SCALE
                isFakeBoldText = fontWeight.weight >= FontWeight.Bold.weight && !typeface.isBold
            })
        }
    }
    val lines = remember(time, measurers, density, angle, radius) {
        val texts = when (layoutId) {
            2 -> listOf(time.replace(":", ""))
            3 -> listOf(time.substringBefore(':'), time.substringAfter(':', ""))
            else -> listOf(time)
        }
        texts.mapIndexed { row, text ->
            measurers[row].measure(text, density.density, radius, angle)
        }
    }
    val padding = with(density) { 3.dp.toPx() }
    val lineGap = max(with(density) { 2.dp.toPx() }, fontPx * .08f)
    val width = (lines.maxOf { it.geometry.width } + padding * 2).coerceAtLeast(1f)
    val textHeight = lines.sumOf { it.stretchHeight.toDouble() }.toFloat().coerceAtLeast(1f)
    val baseFixedHeight = lines.sumOf { (it.geometry.height - it.stretchHeight).toDouble() }.toFloat() +
        lineGap * (lines.size - 1) + padding * 2
    // A squeezed colon can be taller than the digits because its gap stays unchanged.
    // Reserve its overhang rather than clipping either dot at large font sizes.
    val colonInsets = remember(lines, measuredColonGap, stretch, glass, density) {
        lines.map { line ->
            val glyph = line.geometry.glyphs.firstOrNull { it.cell.text == ":" }
            val colonGap = if (stretch < 1f && glyph != null) measuredColonGap.value else null
            if (colonGap == null || glyph == null) 0f to 0f
            else {
                val ink = Rect().also { line.paint.getTextBounds(":", 0, 1, it) }
                val bounds = clockGlyphBounds(glyph.copy(cell = glyph.cell.copy(width = ink.width().toFloat())),
                    ink.top.toFloat(), ink.bottom.toFloat())
                val rimWidth = if (glass) with(density) { .65.dp.toPx() } else 0f
                val shift = (1f - stretch) * (colonGap.size - rimWidth).coerceAtLeast(0f) / 2f *
                    kotlin.math.abs(cos(Math.toRadians(glyph.angle.toDouble())).toFloat())
                val top = line.inkTop + (bounds.top - line.inkTop) * stretch - shift
                val bottom = line.inkTop + (bounds.bottom - line.inkTop) * stretch + shift
                val height = line.geometry.height + line.stretchHeight * (stretch - 1f)
                max(0f, -top) to max(0f, bottom - height)
            }
        }
    }
    val fixedHeight = baseFixedHeight + colonInsets.sumOf { (it.first + it.second).toDouble() }.toFloat()
    val finish = if (fontSize.value >= 18f) WidgetGlassFinish.Clock else WidgetGlassFinish.Detail
    val colors = if (glass && color.alpha > 0f) remember(color, glassBackground, finish) {
        GlassTextColors(color, glassBackground, finish)
    } else null
    val shadow = widgetShadowColor(colors?.ink ?: color, shadowColor).let { it.copy(alpha = it.alpha * color.alpha) }
    val straightGlass = glass && angle == 0f && radius == 0f
    val textMeasurer = rememberClockTextMeasurer()
    // Keep the original Compose paragraph painter, including its font padding, gradient
    // coordinates and shadows. Only glyph placement comes from the spacing geometry.
    val paragraphs = remember(lines, straightGlass, textMeasurer, fontFamily, fontWeight, typeface) {
        if (!straightGlass) emptyList() else lines.map { line ->
            line.geometry.glyphs.distinctBy { it.cell.text }.associate { glyph ->
                glyph.cell.text to textMeasurer.measure(
                    glyph.cell.text,
                    style = TextStyle(
                        fontSize = with(density) { line.paint.textSize.toSp() },
                        fontFamily = fontFamily, fontWeight = fontWeight, fontStyle = FontStyle.Normal,
                    ),
                    softWrap = false, overflow = TextOverflow.Visible,
                )
            }
        }
    }
    val brushes = if (straightGlass && colors != null) remember(colors) {
        Brush.verticalGradient(*colors.fill) to Brush.verticalGradient(*colors.rim)
    } else null
    val lighting = if (!straightGlass && colors != null) remember(lines, angle, colors) {
        lines.map { ClockGlass(it, angle, colors) }
    } else null
    Canvas(Modifier
        // Keep a single readable time for accessibility in every visual variation.
        .semantics { this.text = AnnotatedString(semanticText) }
        .layout { measurable, constraints ->
            // Keep horizontal size and line gaps fixed while changing only glyph height.
            val fit = minOf(1f, constraints.maxWidth / width, constraints.maxHeight / (textHeight + baseFixedHeight)).coerceAtLeast(.0001f)
            val applied = minOf(stretch, ((constraints.maxHeight / fit - fixedHeight) / textHeight).coerceAtLeast(.01f))
            val w = constraints.constrainWidth(ceil(width * fit).toInt())
            val h = constraints.constrainHeight(ceil((textHeight * applied + fixedHeight) * fit).toInt())
            reportStretchHeight?.invoke(textHeight * fit)
            val placeable = measurable.measure(Constraints.fixed(w, h))
            layout(w, h) { placeable.place(0, 0) }
        }) {
        if (color.alpha == 0f || size.width <= 0f || size.height <= 0f) return@Canvas
        val fit = minOf(1f, size.width / width).coerceAtLeast(.0001f)
        val applied = minOf(stretch, ((size.height / fit - fixedHeight) / textHeight).coerceAtLeast(.01f))
        val height = textHeight * applied + fixedHeight
        val canvas = drawContext.canvas.nativeCanvas
        canvas.save()
        canvas.translate((size.width - width * fit) / 2, (size.height - height * fit) / 2)
        canvas.scale(fit, fit)
        var top = padding
        for ((lineIndex, line) in lines.withIndex()) {
            val (paint, geometry) = line
            val left = (width - geometry.width) / 2
            top += colonInsets[lineIndex].first
            canvas.save()
            canvas.translate(left, top + line.inkTop)
            canvas.scale(1f, applied)
            canvas.translate(0f, -line.inkTop)
            if (brushes != null) {
                val textShadow = if (shadow.alpha > 0f)
                    Shadow(shadow, Offset(0f, .75.dp.toPx()), 1.5.dp.toPx()) else Shadow.None
                // Paint the edge first so its shadow never washes over fine strokes.
                for (outline in listOf(true, false)) for (glyph in geometry.glyphs) {
                    val paragraph = paragraphs[lineIndex].getValue(glyph.cell.text)
                    // Compose includes paragraph leading/tracking; align its baseline and
                    // center the glyph in the existing stable numeral slot.
                    val leading = (paragraph.size.width - paint.measureText(glyph.cell.text)) / 2f
                    canvas.save()
                    canvas.translate(glyph.x, glyph.y)
                    drawWithFixedColonGap(canvas, measuredColonGap.takeIf { glyph.cell.text == ":" }, applied, 0f, .65.dp.toPx()) {
                        drawText(paragraph, brush = if (outline) brushes.second else brushes.first,
                            topLeft = Offset(-glyph.cell.inkCenter - leading, -paragraph.firstBaseline),
                            shadow = if (outline) textShadow else Shadow.None,
                            drawStyle = if (outline) Stroke(.65.dp.toPx()) else androidx.compose.ui.graphics.drawscope.Fill)
                    }
                    canvas.restore()
                }
                canvas.restore()
                top += geometry.height + line.stretchHeight * (applied - 1f) + lineGap + colonInsets[lineIndex].second
                continue
            }
            val lineGlass = lighting?.get(lineIndex)
            paint.style = Paint.Style.FILL
            paint.color = color.toArgb()
            if (shadow.alpha > 0f) paint.setShadowLayer(1.5.dp.toPx(), 0f, .75.dp.toPx(), shadow.toArgb())
            else paint.clearShadowLayer()
            // Keep one font-based shader across the line while placing each glyph separately.
            fun drawGlyphs() {
                for (glyph in geometry.glyphs) {
                    canvas.save()
                    canvas.translate(glyph.x, glyph.y)
                    canvas.rotate(glyph.angle)
                    // Compensate the shader for the glyph transform so lighting stays on the line.
                    if (lineGlass != null) paint.shader?.setLocalMatrix(lineGlass.matrix.apply {
                        setRotate(-glyph.angle)
                        preTranslate(-glyph.x, -glyph.y)
                    })
                    drawWithFixedColonGap(canvas, measuredColonGap.takeIf { glyph.cell.text == ":" }, applied,
                        glyph.angle, if (glass) .65.dp.toPx() else 0f) {
                        canvas.drawText(glyph.cell.text, -glyph.cell.inkCenter, 0f, paint)
                    }
                    canvas.restore()
                }
            }
            if (glass) paint.alpha = 255
            if (lineGlass != null) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = .65.dp.toPx()
                paint.shader = lineGlass.rim
                drawGlyphs()
                paint.clearShadowLayer()
                paint.style = Paint.Style.FILL
            }
            paint.shader = lineGlass?.fill
            drawGlyphs()
            paint.shader = null
            canvas.restore()
            top += geometry.height + line.stretchHeight * (applied - 1f) + lineGap + colonInsets[lineIndex].second
        }
        canvas.restore()
    }
}
