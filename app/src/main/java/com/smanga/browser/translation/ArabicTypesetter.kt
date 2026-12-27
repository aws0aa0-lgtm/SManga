package com.smanga.browser.translation

import android.graphics.*
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import com.smanga.browser.model.*
import kotlin.math.abs

/**
 * SManga v1.0.36 Strict-Containment Arabic RTL Typesetter with REAL Multi-Stop Gradient Text!
 *  - Uses detected safeInnerRect (from flood-fill inside enclosed bubble) with inner margin
 *    so Arabic text NEVER spills past oval/jagged bubble borders!
 *  - Supports real android.graphics.LinearGradient matching extracted original text gradient!
 */
class ArabicTypesetter {

    fun drawTranslatedBubbles(
        cleanedBitmap: Bitmap,
        bubbles: List<DetectedBubble>,
        settings: TranslationSettings
    ): Bitmap {
        val canvas = Canvas(cleanedBitmap)
        val typeface = resolveTypeface(settings.font)

        for (bubble in bubbles) {
            val rawText = bubble.translatedText.trim()
            if (rawText.isEmpty()) continue
            val text = applyCasing(rawText, settings.casingMode)
            val fillColor = resolveTextColor(bubble, settings.colorMode)
            val strokeColor = contrastStrokeColor(fillColor)

            // Use exact flood-filled bubble safe interior if detected; shrink slightly for oval curves!
            val inner = bubble.safeInnerRect
            val boxLeft: Int
            val boxTop: Int
            val boxRight: Int
            val boxBottom: Int
            if (inner != null && inner[2] - inner[0] >= 36 && inner[3] - inner[1] >= 24) {
                val iw = inner[2] - inner[0]
                val ih = inner[3] - inner[1]
                // 14% horizontal + 12% vertical inner safety margin keeps lines inside curved oval borders!
                val mx = (iw * 0.14f).toInt().coerceIn(6, 36)
                val my = (ih * 0.12f).toInt().coerceIn(6, 30)
                boxLeft = (inner[0] + mx).coerceAtLeast(2)
                boxTop = (inner[1] + my).coerceAtLeast(2)
                boxRight = (inner[2] - mx).coerceAtMost(cleanedBitmap.width - 2)
                boxBottom = (inner[3] - my).coerceAtMost(cleanedBitmap.height - 2)
            } else {
                // Keep STRICTLY inside OCR bounding box (NEVER expand outward onto dark art!)
                boxLeft = bubble.left.coerceAtLeast(2)
                boxTop = bubble.top.coerceAtLeast(2)
                boxRight = bubble.right.coerceAtMost(cleanedBitmap.width - 2)
                boxBottom = bubble.bottom.coerceAtMost(cleanedBitmap.height - 2)
            }

            val boxW = (boxRight - boxLeft).coerceAtLeast(28)
            val boxH = (boxBottom - boxTop).coerceAtLeast(24)

            // Wrap width tightened slightly further for oval bubbles so top/bottom lines stay well inside!
            val wrapW = if (inner != null) (boxW * 0.90f).toInt().coerceAtLeast(24) else boxW
            val scaleFactor = (settings.textScalePercent / 100f).coerceIn(0.6f, 1.8f)

            val bestSize = findBestFontSize(text, wrapW, boxH, typeface) * scaleFactor
            // Hard clamp so user slider cannot explode past the bubble border if > 100%
            val clampedSize = bestSize.coerceIn(10f, maxOf(56f, boxH * 0.58f))

            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                this.typeface = typeface
                textSize = clampedSize
                color = fillColor
                style = Paint.Style.FILL
            }

            val layout = buildStaticLayout(text, paint, wrapW)
            val textH = layout.height.toFloat().coerceAtLeast(1f)
            val tx = boxLeft + (boxW - wrapW) / 2f
            val ty = boxTop + (boxH - textH) / 2f

            canvas.save()
            canvas.translate(tx, ty.coerceAtLeast(2f))

            // Draw thin crisp readability outline ONLY on gradient/complex/art backgrounds
            if (bubble.bubbleType == BubbleType.GRADIENT_OR_COMPLEX) {
                val strokePaint = TextPaint(paint).apply {
                    shader = null
                    style = Paint.Style.STROKE
                    strokeWidth = (clampedSize * 0.11f).coerceIn(1.5f, 3.2f)
                    strokeJoin = Paint.Join.ROUND
                    strokeCap = Paint.Cap.ROUND
                    color = strokeColor
                    alpha = 215
                }
                buildStaticLayout(text, strokePaint, wrapW).draw(canvas)
            }

            // REAL multi-stop LinearGradient matching the original comic text!
            val useGradient = settings.matchTextGradient &&
                settings.colorMode == TranslationColorMode.ORIGINAL &&
                bubble.hasTextGradient

            if (useGradient) {
                val colors = intArrayOf(
                    bubble.textGradientStart,
                    bubble.textGradientMid,
                    bubble.textGradientEnd
                )
                val positions = floatArrayOf(0f, 0.5f, 1f)
                paint.shader = if (bubble.textGradientVertical) {
                    LinearGradient(0f, 0f, 0f, textH, colors, positions, Shader.TileMode.CLAMP)
                } else {
                    LinearGradient(0f, 0f, wrapW.toFloat(), 0f, colors, positions, Shader.TileMode.CLAMP)
                }
            }

            layout.draw(canvas)
            canvas.restore()
        }
        return cleanedBitmap
    }

    private fun findBestFontSize(
        text: String,
        maxW: Int,
        maxH: Int,
        typeface: Typeface
    ): Float {
        var lo = 9.5f
        var hi = (maxH * 0.55f).coerceIn(14f, 58f)
        var best = lo
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { this.typeface = typeface }
        repeat(11) {
            val mid = (lo + hi) / 2f
            paint.textSize = mid
            val layout = buildStaticLayout(text, paint, maxW)
            if (layout.height <= maxH * 0.96f && !hasClippedLine(layout, maxW)) {
                best = mid
                lo = mid
            } else {
                hi = mid
            }
        }
        return best
    }

    private fun hasClippedLine(layout: StaticLayout, maxW: Int): Boolean {
        for (i in 0 until layout.lineCount) {
            if (layout.getLineWidth(i) > maxW + 1f) return true
        }
        return false
    }

    private fun buildStaticLayout(text: String, paint: TextPaint, width: Int): StaticLayout {
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width.coerceAtLeast(16))
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setTextDirection(TextDirectionHeuristics.RTL)
            .setLineSpacing(0f, 1.07f)
            .setIncludePad(false)
            .build()
    }

    private fun resolveTypeface(font: TranslationFont): Typeface = when (font) {
        TranslationFont.DEFAULT_BOLD -> Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        TranslationFont.DEFAULT_REGULAR -> Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        TranslationFont.SERIF -> Typeface.create(Typeface.SERIF, Typeface.BOLD)
        TranslationFont.CONDENSED -> Typeface.create("sans-serif-condensed", Typeface.BOLD)
    }

    private fun resolveTextColor(bubble: DetectedBubble, mode: TranslationColorMode): Int = when (mode) {
        TranslationColorMode.BLACK -> Color.rgb(16, 16, 20)
        TranslationColorMode.WHITE -> Color.WHITE
        TranslationColorMode.AUTO_CONTRAST -> {
            if (luminance(bubble.backgroundColor) > 130.0) Color.rgb(16, 16, 20) else Color.WHITE
        }
        TranslationColorMode.ORIGINAL -> when (bubble.bubbleType) {
            BubbleType.SOLID_WHITE -> Color.rgb(16, 16, 20)
            BubbleType.SOLID_BLACK -> Color.WHITE
            BubbleType.GRADIENT_OR_COMPLEX -> {
                val bgLum = luminance(bubble.backgroundColor)
                val inkLum = luminance(bubble.textColor)
                if (abs(bgLum - inkLum) < 70.0) {
                    if (bgLum > 130.0) Color.rgb(16, 16, 20) else Color.WHITE
                } else bubble.textColor
            }
        }
    }

    private fun contrastStrokeColor(fillColor: Int): Int =
        if (luminance(fillColor) > 140.0) Color.BLACK else Color.WHITE

    private fun luminance(color: Int): Double =
        0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)

    private fun applyCasing(text: String, mode: TextCasingMode): String = when (mode) {
        TextCasingMode.ORIGINAL -> text
        TextCasingMode.UPPER -> text.uppercase()
        TextCasingMode.LOWER -> text.lowercase()
        TextCasingMode.TITLE -> text.split(" ").joinToString(" ") { w ->
            w.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        }
    }
}
