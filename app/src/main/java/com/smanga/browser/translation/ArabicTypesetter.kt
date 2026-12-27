package com.smanga.browser.translation

import android.graphics.*
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.smanga.browser.model.*
import kotlin.math.abs

/**
 * Native Android StaticLayout Arabic RTL typesetter.
 * Guarantees crisp Arabic glyph shaping, ligatures, diacritics, balanced wrapping,
 * binary-search auto-fit inside each speech bubble, original ink color matching,
 * and subtle outline halo on complex/gradient artwork backgrounds.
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

            // Expand drawing box slightly so Arabic text breathes comfortably inside oval bubbles
            val padX = (bubble.width * 0.08f).toInt().coerceIn(4, 16)
            val padY = (bubble.height * 0.06f).toInt().coerceIn(3, 12)
            val drawLeft = (bubble.left - padX).coerceAtLeast(2)
            val drawTop = (bubble.top - padY).coerceAtLeast(2)
            val drawRight = (bubble.right + padX).coerceAtMost(cleanedBitmap.width - 2)
            val drawBottom = (bubble.bottom + padY).coerceAtMost(cleanedBitmap.height - 2)
            val boxW = (drawRight - drawLeft).coerceAtLeast(24)
            val boxH = (drawBottom - drawTop).coerceAtLeast(20)

            val scaleFactor = (settings.textScalePercent / 100f).coerceIn(0.5f, 2.0f)

            // Binary-search optimal font size that fits cleanly inside the bubble
            val bestSize = findBestFontSize(text, boxW, boxH, typeface) * scaleFactor
            val clampedSize = bestSize.coerceIn(11f, maxOf(72f, boxH * 0.72f))

            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                this.typeface = typeface
                textSize = clampedSize
                color = fillColor
                style = Paint.Style.FILL
            }

            val layout = buildStaticLayout(text, paint, boxW)
            val textH = layout.height.toFloat()
            val tx = drawLeft.toFloat()
            val ty = drawTop + (boxH - textH) / 2f

            canvas.save()
            canvas.translate(tx, ty.coerceAtLeast(2f))

            // Draw crisp outline halo on gradient/complex art backgrounds so text pops cleanly!
            if (bubble.bubbleType == BubbleType.GRADIENT_OR_COMPLEX) {
                val strokePaint = TextPaint(paint).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = (clampedSize * 0.14f).coerceIn(2.0f, 5.5f)
                    strokeJoin = Paint.Join.ROUND
                    color = strokeColor
                    alpha = 210
                }
                buildStaticLayout(text, strokePaint, boxW).draw(canvas)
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
        var lo = 10f
        var hi = (maxH * 0.65f).coerceIn(14f, 68f)
        var best = lo
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { this.typeface = typeface }
        repeat(10) {
            val mid = (lo + hi) / 2f
            paint.textSize = mid
            val layout = buildStaticLayout(text, paint, maxW)
            if (layout.height <= maxH * 1.04f && !hasClippedLine(layout, maxW)) {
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
            if (layout.getLineWidth(i) > maxW + 2f) return true
        }
        return false
    }

    private fun buildStaticLayout(text: String, paint: TextPaint, width: Int): StaticLayout {
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width.coerceAtLeast(16))
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(0f, 1.06f)
            .setIncludePad(false)
            .build()
    }

    private fun resolveTypeface(font: TranslationFont): Typeface {
        return when (font) {
            TranslationFont.DEFAULT_BOLD -> Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            TranslationFont.DEFAULT_REGULAR -> Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            TranslationFont.SERIF -> Typeface.create(Typeface.SERIF, Typeface.BOLD)
            TranslationFont.CONDENSED -> Typeface.create("sans-serif-condensed", Typeface.BOLD)
        }
    }

    private fun resolveTextColor(bubble: DetectedBubble, mode: TranslationColorMode): Int {
        return when (mode) {
            TranslationColorMode.BLACK -> Color.rgb(18, 18, 22)
            TranslationColorMode.WHITE -> Color.WHITE
            TranslationColorMode.AUTO_CONTRAST -> {
                if (luminance(bubble.backgroundColor) > 130.0) Color.rgb(18, 18, 22) else Color.WHITE
            }
            TranslationColorMode.ORIGINAL -> {
                val bgLum = luminance(bubble.backgroundColor)
                val inkLum = luminance(bubble.textColor)
                // Guard readability if OCR sampled a low-contrast edge pixel
                if (abs(bgLum - inkLum) < 60.0) {
                    if (bgLum > 130.0) Color.rgb(18, 18, 22) else Color.WHITE
                } else {
                    bubble.textColor
                }
            }
        }
    }

    private fun contrastStrokeColor(fillColor: Int): Int {
        return if (luminance(fillColor) > 140.0) Color.BLACK else Color.WHITE
    }

    private fun luminance(color: Int): Double {
        return 0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)
    }

    private fun applyCasing(text: String, mode: TextCasingMode): String {
        return when (mode) {
            TextCasingMode.ORIGINAL -> text
            TextCasingMode.UPPER -> text.uppercase()
            TextCasingMode.LOWER -> text.lowercase()
            TextCasingMode.TITLE -> text.split(" ").joinToString(" ") { word ->
                word.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
            }
        }
    }
}
