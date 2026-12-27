package com.smanga.browser.translation

import android.graphics.*
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import com.smanga.browser.model.*
import kotlin.math.abs

/**
 * Clean comic-grade Arabic RTL typesetter.
 *  - SOLID_WHITE bubbles: crisp sharp dark-black Arabic text, ZERO outline halo.
 *  - SOLID_BLACK bubbles: crisp sharp white Arabic text, ZERO outline halo.
 *  - GRADIENT_OR_COMPLEX bubbles: clean readable text with thin balanced contrast halo.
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

            // Comfortable padding around bubble text area
            val padX = (bubble.width * 0.10f).toInt().coerceIn(4, 20)
            val padY = (bubble.height * 0.08f).toInt().coerceIn(3, 14)
            val drawLeft = (bubble.left - padX).coerceAtLeast(2)
            val drawTop = (bubble.top - padY).coerceAtLeast(2)
            val drawRight = (bubble.right + padX).coerceAtMost(cleanedBitmap.width - 2)
            val drawBottom = (bubble.bottom + padY).coerceAtMost(cleanedBitmap.height - 2)
            val boxW = (drawRight - drawLeft).coerceAtLeast(24)
            val boxH = (drawBottom - drawTop).coerceAtLeast(20)

            val scaleFactor = (settings.textScalePercent / 100f).coerceIn(0.6f, 1.8f)

            val bestSize = findBestFontSize(text, boxW, boxH, typeface) * scaleFactor
            val clampedSize = bestSize.coerceIn(11f, maxOf(64f, boxH * 0.65f))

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

            // Draw thin, clean outline halo ONLY on multi-color / gradient art backgrounds!
            if (bubble.bubbleType == BubbleType.GRADIENT_OR_COMPLEX) {
                val strokePaint = TextPaint(paint).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = (clampedSize * 0.10f).coerceIn(1.5f, 3.2f)
                    strokeJoin = Paint.Join.ROUND
                    strokeCap = Paint.Cap.ROUND
                    color = strokeColor
                    alpha = 200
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
        var hi = (maxH * 0.60f).coerceIn(14f, 62f)
        var best = lo
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { this.typeface = typeface }
        repeat(10) {
            val mid = (lo + hi) / 2f
            paint.textSize = mid
            val layout = buildStaticLayout(text, paint, maxW)
            if (layout.height <= maxH * 1.02f && !hasClippedLine(layout, maxW)) {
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
            .setTextDirection(TextDirectionHeuristics.RTL)
            .setLineSpacing(0f, 1.08f)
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
            TranslationColorMode.BLACK -> Color.rgb(16, 16, 20)
            TranslationColorMode.WHITE -> Color.WHITE
            TranslationColorMode.AUTO_CONTRAST -> {
                if (luminance(bubble.backgroundColor) > 130.0) Color.rgb(16, 16, 20) else Color.WHITE
            }
            TranslationColorMode.ORIGINAL -> {
                when (bubble.bubbleType) {
                    BubbleType.SOLID_WHITE -> Color.rgb(16, 16, 20)
                    BubbleType.SOLID_BLACK -> Color.WHITE
                    BubbleType.GRADIENT_OR_COMPLEX -> {
                        val bgLum = luminance(bubble.backgroundColor)
                        val inkLum = luminance(bubble.textColor)
                        if (abs(bgLum - inkLum) < 70.0) {
                            if (bgLum > 130.0) Color.rgb(16, 16, 20) else Color.WHITE
                        } else {
                            bubble.textColor
                        }
                    }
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
