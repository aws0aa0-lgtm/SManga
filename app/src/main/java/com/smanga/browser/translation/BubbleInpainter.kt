package com.smanga.browser.translation

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import com.smanga.browser.SMangaApp
import com.smanga.browser.model.BubbleType
import com.smanga.browser.model.DetectedBubble
import com.smanga.browser.model.LineBox
import org.opencv.android.Utils
import org.opencv.core.*
import org.opencv.imgproc.Imgproc
import org.opencv.photo.Photo
import kotlin.math.*

/**
 * REAL Text Deletion & Bubble Reconstruction Engine powered by OpenCV 4.10.
 *
 * Fixed & hardened:
 *  - Fixed critical BGR channel bug (previous Mat.ones() set only Blue=1, Green=0, Red=0!).
 *    Now uses Scalar(1.0, 1.0, 1.0) so ALL 3 color channels blend cleanly with zero color shift.
 *  - Accurate bubble background classifier using pixel ratio dominance:
 *      * SOLID_WHITE: pure white/off-white bubbles -> crisp exact-white ink deletion mask
 *        (never touches outer jagged/oval borders!).
 *      * SOLID_BLACK: pure black/near-black bubbles -> crisp exact-black ink deletion mask.
 *      * GRADIENT_OR_COMPLEX: truly multi-color / gradient / textured / art / SFX ->
 *        NO flat mask! Precise stroke mask + dual-pass OpenCV Telea + Navier-Stokes
 *        + bilateral smoothing so old letters vanish completely with seamless gradient restoration.
 */
class BubbleInpainter {

    fun cleanBubblesInPlace(
        bitmap: Bitmap,
        bubbles: List<DetectedBubble>,
        inpaintRadius: Int = 5,
        useRealInpaintingForGradients: Boolean = true
    ): Bitmap {
        if (bubbles.isEmpty()) return bitmap
        val mutable = if (bitmap.isMutable) bitmap else bitmap.copy(Bitmap.Config.ARGB_8888, true)

        if (!SMangaApp.instance.openCvReady) {
            Log.w("BubbleInpainter", "OpenCV not initialized; using Kotlin fallback")
            for (bubble in bubbles) {
                classifyAndCleanFallback(mutable, bubble)
            }
            return mutable
        }

        val fullRgba = Mat()
        Utils.bitmapToMat(mutable, fullRgba)
        val fullBgr = Mat()
        Imgproc.cvtColor(fullRgba, fullBgr, Imgproc.COLOR_RGBA2BGR)

        val imgW = fullBgr.cols()
        val imgH = fullBgr.rows()

        for (bubble in bubbles) {
            try {
                processSingleBubbleOpenCv(fullBgr, imgW, imgH, bubble, inpaintRadius, useRealInpaintingForGradients)
            } catch (t: Throwable) {
                Log.e("BubbleInpainter", "Failed cleaning bubble '${bubble.originalText}': ${t.message}", t)
            }
        }

        Imgproc.cvtColor(fullBgr, fullRgba, Imgproc.COLOR_BGR2RGBA)
        Utils.matToBitmap(fullRgba, mutable)
        fullBgr.release()
        fullRgba.release()
        return mutable
    }

    private fun processSingleBubbleOpenCv(
        fullBgr: Mat,
        imgW: Int,
        imgH: Int,
        bubble: DetectedBubble,
        inpaintRadius: Int,
        useRealInpainting: Boolean
    ) {
        val pad = max(14, min(26, (min(bubble.width, bubble.height) * 0.16f).toInt()))
        val rx1 = (bubble.left - pad).coerceIn(0, imgW - 1)
        val ry1 = (bubble.top - pad).coerceIn(0, imgH - 1)
        val rx2 = (bubble.right + pad).coerceIn(rx1 + 4, imgW)
        val ry2 = (bubble.bottom + pad).coerceIn(ry1 + 4, imgH)
        val roiRect = Rect(rx1, ry1, rx2 - rx1, ry2 - ry1)

        val roiBgr = fullBgr.submat(roiRect)
        val roiLab = Mat()
        Imgproc.cvtColor(roiBgr, roiLab, Imgproc.COLOR_BGR2Lab)

        // 1) Classify background homogeneity robustly (immune to dark jagged bubble outlines!)
        val analysis = analyzeBubbleBackground(roiBgr, roiLab, bubble, rx1, ry1)
        bubble.bubbleType = analysis.type
        bubble.backgroundColor = analysis.dominantBgColor
        bubble.textColor = analysis.dominantTextColor

        // 2) Build precise stroke-level mask strictly covering ALL letters, italics, punctuation & halos
        val strokeMask = buildPreciseStrokeMask(roiBgr, roiLab, bubble, rx1, ry1, analysis)

        val nonZero = Core.countNonZero(strokeMask)
        if (nonZero > 0) {
            if (analysis.type == BubbleType.SOLID_WHITE || analysis.type == BubbleType.SOLID_BLACK || !useRealInpainting) {
                // Fast, spotless solid fill strictly over erased letter strokes!
                val bgScalar = Scalar(
                    Color.blue(analysis.dominantBgColor).toDouble(),
                    Color.green(analysis.dominantBgColor).toDouble(),
                    Color.red(analysis.dominantBgColor).toDouble()
                )
                roiBgr.setTo(bgScalar, strokeMask)
            } else {
                // === REAL PIXEL DELETION & BUBBLE RECONSTRUCTION (NO FLAT MASK!) ===
                val radius = inpaintRadius.coerceIn(4, 12).toDouble()

                // Pass 1: Fast Marching Method (Telea) propagates surrounding gradient colors inward
                val inpaintTelea = Mat()
                Photo.inpaint(roiBgr, strokeMask, inpaintTelea, radius, Photo.INPAINT_TELEA)

                // Pass 2: Navier-Stokes isophote continuation smooths curved transitions
                val inpaintNs = Mat()
                Photo.inpaint(roiBgr, strokeMask, inpaintNs, radius + 2.0, Photo.INPAINT_NS)

                // Blend 60% Telea + 40% NS
                val blended = Mat()
                Core.addWeighted(inpaintTelea, 0.60, inpaintNs, 0.40, 0.0, blended)

                // Pass 3: Gentle bilateral smoothing strictly inside the reconstructed region
                val smoothed = Mat()
                Imgproc.bilateralFilter(blended, smoothed, 7, 36.0, 36.0)
                val innerBlend = Mat()
                Core.addWeighted(blended, 0.45, smoothed, 0.55, 0.0, innerBlend)

                // 3-channel feathered alpha blend — ALL 3 channels (B, G, R) = 1.0 in onesMat!
                val maskFloat = Mat()
                strokeMask.convertTo(maskFloat, CvType.CV_32FC1, 1.0 / 255.0)
                val maskFeather = Mat()
                Imgproc.GaussianBlur(maskFloat, maskFeather, Size(3.0, 3.0), 0.7)

                val origF = Mat()
                val recF = Mat()
                roiBgr.convertTo(origF, CvType.CV_32FC3)
                innerBlend.convertTo(recF, CvType.CV_32FC3)

                val alpha3 = Mat()
                Core.merge(listOf(maskFeather, maskFeather, maskFeather), alpha3)

                // CRITICAL FIX: Scalar(1.0, 1.0, 1.0), NOT Mat.ones()!
                val onesMat = Mat(alpha3.size(), CvType.CV_32FC3, Scalar(1.0, 1.0, 1.0))
                val invAlpha3 = Mat()
                Core.subtract(onesMat, alpha3, invAlpha3)

                val partRec = Mat()
                val partOrig = Mat()
                Core.multiply(recF, alpha3, partRec)
                Core.multiply(origF, invAlpha3, partOrig)

                val outF = Mat()
                Core.add(partRec, partOrig, outF)
                outF.convertTo(roiBgr, CvType.CV_8UC3)

                // Release all intermediate mats
                inpaintTelea.release(); inpaintNs.release(); blended.release()
                smoothed.release(); innerBlend.release()
                maskFloat.release(); maskFeather.release()
                origF.release(); recF.release(); alpha3.release()
                onesMat.release(); invAlpha3.release()
                partRec.release(); partOrig.release(); outF.release()
            }
        }

        roiLab.release()
        strokeMask.release()
        roiBgr.release()
    }

    private data class BgAnalysis(
        val type: BubbleType,
        val dominantBgColor: Int,
        val dominantTextColor: Int,
        val bgLab: DoubleArray
    )

    /**
     * Classifies pure SOLID_WHITE vs pure SOLID_BLACK vs GRADIENT_OR_COMPLEX
     * using pixel ratio dominance inside the bubble interior + immediate surround.
     *
     * This is completely immune to jagged black comic bubble outlines that used to
     * inflate stdDev and wrongly classify every pure white speech bubble as gradient!
     */
    private fun analyzeBubbleBackground(
        roiBgr: Mat,
        roiLab: Mat,
        bubble: DetectedBubble,
        rx1: Int,
        ry1: Int
    ): BgAnalysis {
        val h = roiBgr.rows()
        val w = roiBgr.cols()

        // Inner bubble bounds (tightly around the text lines, avoiding far outer jagged border)
        val bx1 = (bubble.left - rx1 - 6).coerceIn(0, w - 1)
        val by1 = (bubble.top - ry1 - 6).coerceIn(0, h - 1)
        val bx2 = (bubble.right - rx1 + 6).coerceIn(bx1 + 1, w)
        val by2 = (bubble.bottom - ry1 + 6).coerceIn(by1 + 1, h)

        var nearWhiteCount = 0
        var nearBlackCount = 0
        var coloredCount = 0
        var totalSamples = 0

        val whiteR = ArrayList<Int>()
        val whiteG = ArrayList<Int>()
        val whiteB = ArrayList<Int>()
        val blackR = ArrayList<Int>()
        val blackG = ArrayList<Int>()
        val blackB = ArrayList<Int>()
        val allR = ArrayList<Int>()
        val allG = ArrayList<Int>()
        val allB = ArrayList<Int>()
        val bgLabL = ArrayList<Double>()
        val bgLabA = ArrayList<Double>()
        val bgLabB = ArrayList<Double>()

        val bgrBuf = ByteArray(3)
        val labBuf = ByteArray(3)
        val step = max(1, ((bx2 - bx1) * (by2 - by1)) / 2400)
        var counter = 0

        for (y in by1 until by2) {
            for (x in bx1 until bx2) {
                if (counter++ % step != 0) continue
                roiBgr.get(y, x, bgrBuf)
                val b = bgrBuf[0].toInt() and 0xFF
                val g = bgrBuf[1].toInt() and 0xFF
                val r = bgrBuf[2].toInt() and 0xFF
                val maxC = max(r, max(g, b))
                val minC = min(r, min(g, b))
                val chroma = maxC - minC

                totalSamples++
                allR.add(r); allG.add(g); allB.add(b)
                roiLab.get(y, x, labBuf)
                bgLabL.add((labBuf[0].toInt() and 0xFF).toDouble())
                bgLabA.add((labBuf[1].toInt() and 0xFF).toDouble())
                bgLabB.add((labBuf[2].toInt() and 0xFF).toDouble())

                when {
                    r >= 220 && g >= 220 && b >= 220 && chroma <= 24 -> {
                        nearWhiteCount++
                        whiteR.add(r); whiteG.add(g); whiteB.add(b)
                    }
                    r <= 40 && g <= 40 && b <= 40 && chroma <= 24 -> {
                        nearBlackCount++
                        blackR.add(r); blackG.add(g); blackB.add(b)
                    }
                    chroma > 28 -> {
                        coloredCount++
                    }
                }
            }
        }

        if (totalSamples < 16) {
            return BgAnalysis(
                type = BubbleType.SOLID_WHITE,
                dominantBgColor = Color.WHITE,
                dominantTextColor = Color.rgb(16, 16, 20),
                bgLab = doubleArrayOf(255.0, 128.0, 128.0)
            )
        }

        val whiteRatio = nearWhiteCount.toFloat() / totalSamples
        val blackRatio = nearBlackCount.toFloat() / totalSamples
        val coloredRatio = coloredCount.toFloat() / totalSamples

        // Decision:
        // Note: Black text inside a pure white speech bubble covers ~10%-28% of the box;
        // the remaining ~60%-88% is pure near-white! Opposite for black bubbles.
        val type = when {
            whiteRatio >= 0.45f && coloredRatio <= 0.14f -> BubbleType.SOLID_WHITE
            blackRatio >= 0.45f && coloredRatio <= 0.14f && whiteRatio < 0.28f -> BubbleType.SOLID_BLACK
            else -> BubbleType.GRADIENT_OR_COMPLEX
        }

        val dominantBgColor = when (type) {
            BubbleType.SOLID_WHITE -> Color.rgb(medianInt(whiteR), medianInt(whiteG), medianInt(whiteB))
            BubbleType.SOLID_BLACK -> Color.rgb(medianInt(blackR), medianInt(blackG), medianInt(blackB))
            BubbleType.GRADIENT_OR_COMPLEX -> Color.rgb(medianInt(allR), medianInt(allG), medianInt(allB))
        }

        val bgLab = when (type) {
            BubbleType.SOLID_WHITE -> rgbToOpenCvLab(dominantBgColor)
            BubbleType.SOLID_BLACK -> rgbToOpenCvLab(dominantBgColor)
            BubbleType.GRADIENT_OR_COMPLEX -> doubleArrayOf(median(bgLabL), median(bgLabA), median(bgLabB))
        }

        val inkColor = sampleTextInkColor(roiBgr, roiLab, bx1, by1, bx2, by2, bgLab, type)

        return BgAnalysis(
            type = type,
            dominantBgColor = dominantBgColor,
            dominantTextColor = inkColor,
            bgLab = bgLab
        )
    }

    private fun sampleTextInkColor(
        roiBgr: Mat,
        roiLab: Mat,
        bx1: Int,
        by1: Int,
        bx2: Int,
        by2: Int,
        bgLab: DoubleArray,
        type: BubbleType
    ): Int {
        if (type == BubbleType.SOLID_WHITE) return Color.rgb(16, 16, 20)
        if (type == BubbleType.SOLID_BLACK) return Color.WHITE

        data class Px(val dist: Double, val r: Int, val g: Int, val b: Int)
        val candidates = ArrayList<Px>()
        val labBuf = ByteArray(3)
        val bgrBuf = ByteArray(3)
        val stride = max(1, ((bx2 - bx1) * (by2 - by1)) / 1800)
        var c = 0
        for (y in by1 until by2) {
            for (x in bx1 until bx2) {
                if (c++ % stride != 0) continue
                roiLab.get(y, x, labBuf)
                val l = (labBuf[0].toInt() and 0xFF).toDouble()
                val a = (labBuf[1].toInt() and 0xFF).toDouble()
                val b = (labBuf[2].toInt() and 0xFF).toDouble()
                val d = sqrt((l - bgLab[0]).pow(2) + (a - bgLab[1]).pow(2) + (b - bgLab[2]).pow(2))
                if (d > 48.0) {
                    roiBgr.get(y, x, bgrBuf)
                    candidates.add(Px(d, bgrBuf[2].toInt() and 0xFF, bgrBuf[1].toInt() and 0xFF, bgrBuf[0].toInt() and 0xFF))
                }
            }
        }
        if (candidates.size < 8) {
            return if (bgLab[0] < 128.0) Color.WHITE else Color.rgb(16, 16, 20)
        }
        candidates.sortByDescending { it.dist }
        val top = candidates.take(max(8, candidates.size / 3))
        return Color.rgb(
            medianInt(top.map { it.r }),
            medianInt(top.map { it.g }),
            medianInt(top.map { it.b })
        )
    }

    /**
     * Builds a comprehensive stroke-level text mask inside OCR line boxes
     * so ZERO pixel of old English/Korean/Japanese text or anti-aliased outline survives!
     */
    private fun buildPreciseStrokeMask(
        roiBgr: Mat,
        roiLab: Mat,
        bubble: DetectedBubble,
        rx1: Int,
        ry1: Int,
        analysis: BgAnalysis
    ): Mat {
        val h = roiBgr.rows()
        val w = roiBgr.cols()

        val allowedMask = Mat.zeros(h, w, CvType.CV_8UC1)
        val linePad = if (analysis.type == BubbleType.GRADIENT_OR_COMPLEX) 6 else 5
        for (line: LineBox in bubble.lines) {
            if (line.polygon.size >= 3) {
                val polyMask = Mat.zeros(h, w, CvType.CV_8UC1)
                val pts = line.polygon.map { (px, py) ->
                    Point(
                        (px - rx1).toDouble().coerceIn(0.0, (w - 1).toDouble()),
                        (py - ry1).toDouble().coerceIn(0.0, (h - 1).toDouble())
                    )
                }
                val mop = MatOfPoint(*pts.toTypedArray())
                Imgproc.fillPoly(polyMask, listOf(mop), Scalar(255.0))
                mop.release()
                val k = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(linePad * 2.0 + 1, linePad * 2.0 + 1))
                val expanded = Mat()
                Imgproc.dilate(polyMask, expanded, k)
                Core.bitwise_or(allowedMask, expanded, allowedMask)
                k.release(); expanded.release(); polyMask.release()
            } else {
                val lx1 = (line.left - rx1 - linePad).coerceIn(0, w - 1)
                val ly1 = (line.top - ry1 - linePad).coerceIn(0, h - 1)
                val lx2 = (line.right - rx1 + linePad).coerceIn(lx1 + 1, w)
                val ly2 = (line.bottom - ry1 + linePad).coerceIn(ly1 + 1, h)
                Imgproc.rectangle(
                    allowedMask,
                    Point(lx1.toDouble(), ly1.toDouble()),
                    Point(lx2.toDouble(), ly2.toDouble()),
                    Scalar(255.0),
                    -1
                )
            }
        }

        val gray = Mat()
        Imgproc.cvtColor(roiBgr, gray, Imgproc.COLOR_BGR2GRAY)
        val rawMask = Mat.zeros(h, w, CvType.CV_8UC1)

        if (analysis.type == BubbleType.SOLID_WHITE) {
            // Erase EVERY pixel darker than off-white (catches black ink + gray anti-aliasing + shadows!)
            Imgproc.threshold(gray, rawMask, 224.0, 255.0, Imgproc.THRESH_BINARY_INV)
        } else if (analysis.type == BubbleType.SOLID_BLACK) {
            // Erase EVERY pixel brighter than near-black (catches white ink + gray anti-aliasing!)
            Imgproc.threshold(gray, rawMask, 46.0, 255.0, Imgproc.THRESH_BINARY)
        } else {
            // === GRADIENT / MULTI-COLOR REAL TEXT MASK ===
            val kSize = (min(w, h) / 4).coerceIn(15, 35)
            val oddK = if (kSize % 2 == 0) kSize + 1 else kSize
            val bgEst = Mat()
            Imgproc.medianBlur(roiLab, bgEst, oddK)
            Imgproc.GaussianBlur(bgEst, bgEst, Size(15.0, 15.0), 0.0)

            val diff = Mat()
            Core.absdiff(roiLab, bgEst, diff)
            val ch = ArrayList<Mat>(3)
            Core.split(diff, ch)
            val deltaE = Mat()
            Core.addWeighted(ch[0], 1.0, ch[1], 1.2, 0.0, deltaE)
            Core.addWeighted(deltaE, 1.0, ch[2], 1.2, 0.0, deltaE)

            val deltaMask = Mat()
            Imgproc.threshold(deltaE, deltaMask, 18.0, 255.0, Imgproc.THRESH_BINARY)

            // TopHat (bright text) + BlackHat (dark text) catch thin/italic/broken strokes
            val morphK = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(17.0, 17.0))
            val topHat = Mat()
            val blackHat = Mat()
            Imgproc.morphologyEx(gray, topHat, Imgproc.MORPH_TOPHAT, morphK)
            Imgproc.morphologyEx(gray, blackHat, Imgproc.MORPH_BLACKHAT, morphK)

            val topMask = Mat()
            val blackMask = Mat()
            Imgproc.threshold(topHat, topMask, 22.0, 255.0, Imgproc.THRESH_BINARY)
            Imgproc.threshold(blackHat, blackMask, 22.0, 255.0, Imgproc.THRESH_BINARY)

            Core.bitwise_or(deltaMask, topMask, rawMask)
            Core.bitwise_or(rawMask, blackMask, rawMask)

            bgEst.release(); diff.release(); deltaE.release(); deltaMask.release()
            morphK.release(); topHat.release(); blackHat.release()
            topMask.release(); blackMask.release()
            ch.forEach { it.release() }
        }

        // Restrict strictly inside OCR line boxes
        val constrained = Mat()
        Core.bitwise_and(rawMask, allowedMask, constrained)

        // Dilate slightly to swallow anti-aliased halos, colored strokes & shadows
        val dilateSz = if (analysis.type == BubbleType.GRADIENT_OR_COMPLEX) 7.0 else 5.0
        val dilateK = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(dilateSz, dilateSz))
        val dilated = Mat()
        Imgproc.dilate(constrained, dilated, dilateK)

        // Close tiny interior holes inside hollow/broken letters
        val closeK = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(5.0, 5.0))
        val closed = Mat()
        Imgproc.morphologyEx(dilated, closed, Imgproc.MORPH_CLOSE, closeK)

        // Clamp strictly within slightly expanded allowedMask so bubble border is never harmed
        val safetyMask = Mat()
        val safetyK = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(5.0, 5.0))
        Imgproc.dilate(allowedMask, safetyMask, safetyK)
        Core.bitwise_and(closed, safetyMask, closed)

        gray.release(); rawMask.release(); allowedMask.release()
        constrained.release(); dilateK.release(); dilated.release()
        closeK.release(); safetyK.release(); safetyMask.release()
        return closed
    }

    private fun rgbToOpenCvLab(color: Int): DoubleArray {
        val m = Mat(1, 1, CvType.CV_8UC3, Scalar(Color.blue(color).toDouble(), Color.green(color).toDouble(), Color.red(color).toDouble()))
        val lab = Mat()
        Imgproc.cvtColor(m, lab, Imgproc.COLOR_BGR2Lab)
        val b = ByteArray(3)
        lab.get(0, 0, b)
        m.release(); lab.release()
        return doubleArrayOf(
            (b[0].toInt() and 0xFF).toDouble(),
            (b[1].toInt() and 0xFF).toDouble(),
            (b[2].toInt() and 0xFF).toDouble()
        )
    }

    private fun classifyAndCleanFallback(bitmap: Bitmap, bubble: DetectedBubble) {
        val w = bitmap.width
        val h = bitmap.height
        val x1 = bubble.left.coerceIn(0, w - 1)
        val y1 = bubble.top.coerceIn(0, h - 1)
        val x2 = bubble.right.coerceIn(x1 + 1, w)
        val y2 = bubble.bottom.coerceIn(y1 + 1, h)
        var whiteCount = 0; var blackCount = 0; var total = 0
        for (y in y1 until y2 step max(1, (y2 - y1) / 16)) {
            for (x in x1 until x2 step max(1, (x2 - x1) / 16)) {
                val p = bitmap.getPixel(x, y)
                val avg = (Color.red(p) + Color.green(p) + Color.blue(p)) / 3
                total++
                if (avg > 215) whiteCount++ else if (avg < 40) blackCount++
            }
        }
        val bg = if (whiteCount >= blackCount) Color.WHITE else Color.rgb(12, 12, 14)
        bubble.backgroundColor = bg
        bubble.bubbleType = if (whiteCount >= blackCount) BubbleType.SOLID_WHITE else BubbleType.SOLID_BLACK
        bubble.textColor = if (whiteCount >= blackCount) Color.rgb(16, 16, 20) else Color.WHITE
        for (y in y1 until y2) {
            for (x in x1 until x2) {
                bitmap.setPixel(x, y, bg)
            }
        }
    }

    private fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val s = values.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 0) (s[m - 1] + s[m]) / 2.0 else s[m]
    }

    private fun medianInt(values: List<Int>): Int {
        if (values.isEmpty()) return 0
        val s = values.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 0) (s[m - 1] + s[m]) / 2 else s[m]
    }
}
