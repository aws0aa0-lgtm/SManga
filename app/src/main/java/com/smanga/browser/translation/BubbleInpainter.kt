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
 * Strictly implements the user's exact specification:
 *  - Solid WHITE or SOLID BLACK bubbles -> crisp edge-matched solid mask fill (fast, clean, never touches borders).
 *  - Multi-color / GRADIENT / textured / SFX bubbles -> NO FLAT MASK!
 *    Builds a precise stroke-level mask (Lab ΔE from smooth local background + TopHat/BlackHat + adaptive cues
 *    + halo dilation) and performs REAL pixel removal & bubble reconstruction using dual-pass
 *    OpenCV Telea (Fast Marching) + Navier-Stokes inpainting blended seamlessly across the gradient!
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
            Log.w("BubbleInpainter", "OpenCV not initialized; using Kotlin harmonic fallback")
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
        val pad = max(14, min(28, (min(bubble.width, bubble.height) * 0.18f).toInt()))
        val rx1 = (bubble.left - pad).coerceIn(0, imgW - 1)
        val ry1 = (bubble.top - pad).coerceIn(0, imgH - 1)
        val rx2 = (bubble.right + pad).coerceIn(rx1 + 2, imgW)
        val ry2 = (bubble.bottom + pad).coerceIn(ry1 + 2, imgH)
        val roiRect = Rect(rx1, ry1, rx2 - rx1, ry2 - ry1)

        val roiBgr = fullBgr.submat(roiRect)
        val roiLab = Mat()
        Imgproc.cvtColor(roiBgr, roiLab, Imgproc.COLOR_BGR2Lab)

        // 1) Classify background homogeneity strictly from border ring + non-text surround
        val analysis = analyzeBubbleBackground(roiBgr, roiLab, bubble, rx1, ry1)
        bubble.bubbleType = analysis.type
        bubble.backgroundColor = analysis.medianBgColor
        bubble.textColor = analysis.dominantTextColor

        // 2) Build precise stroke-level mask strictly inside OCR line boxes
        val strokeMask = buildPreciseStrokeMask(roiBgr, roiLab, bubble, rx1, ry1, analysis)

        val nonZero = Core.countNonZero(strokeMask)
        if (nonZero > 0) {
            if (analysis.type == BubbleType.SOLID_WHITE || analysis.type == BubbleType.SOLID_BLACK || !useRealInpainting) {
                // Fast, crisp solid fill mask ONLY for pure solid white/black bubbles
                val bgScalar = Scalar(
                    Color.blue(analysis.medianBgColor).toDouble(),
                    Color.green(analysis.medianBgColor).toDouble(),
                    Color.red(analysis.medianBgColor).toDouble()
                )
                roiBgr.setTo(bgScalar, strokeMask)
            } else {
                // === REAL PIXEL DELETION & BUBBLE RECONSTRUCTION (NO FLAT MASK!) ===
                val radius = inpaintRadius.coerceIn(3, 12).toDouble()

                // Pass 1: Fast Marching Method (Telea) restores smooth gradients & color flow
                val inpaintTelea = Mat()
                Photo.inpaint(roiBgr, strokeMask, inpaintTelea, radius, Photo.INPAINT_TELEA)

                // Pass 2: Navier-Stokes isophote continuation preserves curved lines & multi-color transitions
                val inpaintNs = Mat()
                Photo.inpaint(roiBgr, strokeMask, inpaintNs, radius + 2.0, Photo.INPAINT_NS)

                // Blend 60% Telea + 40% NS for crisp, artifact-free reconstruction
                val blended = Mat()
                Core.addWeighted(inpaintTelea, 0.60, inpaintNs, 0.40, 0.0, blended)

                // Pass 3: Gentle edge-preserving bilateral smooth strictly on the reconstructed mask region
                // so multi-color gradients show ZERO residual blotchiness or ghosting
                val smoothed = Mat()
                Imgproc.bilateralFilter(blended, smoothed, 7, 38.0, 38.0)

                // Softly blend interior reconstructed pixels back into original untouched ROI
                val innerBlend = Mat()
                Core.addWeighted(blended, 0.45, smoothed, 0.55, 0.0, innerBlend)

                // Apply subtle 1-pixel feather along mask boundary so transition is invisible
                val maskFloat = Mat()
                strokeMask.convertTo(maskFloat, CvType.CV_32FC1, 1.0 / 255.0)
                val maskFeather = Mat()
                Imgproc.GaussianBlur(maskFloat, maskFeather, Size(3.0, 3.0), 0.8)

                val origF = Mat()
                val recF = Mat()
                roiBgr.convertTo(origF, CvType.CV_32FC3)
                innerBlend.convertTo(recF, CvType.CV_32FC3)

                val alpha3 = Mat()
                val alphaList = listOf(maskFeather, maskFeather, maskFeather)
                Core.merge(alphaList, alpha3)
                val onesMat = Mat.ones(alpha3.size(), alpha3.type())
                val invAlpha3 = Mat()
                Core.subtract(onesMat, alpha3, invAlpha3)
                onesMat.release()

                val partRec = Mat()
                val partOrig = Mat()
                Core.multiply(recF, alpha3, partRec)
                Core.multiply(origF, invAlpha3, partOrig)

                val outF = Mat()
                Core.add(partRec, partOrig, outF)
                outF.convertTo(roiBgr, CvType.CV_8UC3)

                // Release mats
                inpaintTelea.release(); inpaintNs.release(); blended.release()
                smoothed.release(); innerBlend.release()
                maskFloat.release(); maskFeather.release()
                origF.release(); recF.release(); alpha3.release(); invAlpha3.release()
                partRec.release(); partOrig.release(); outF.release()
            }
        }

        roiLab.release()
        strokeMask.release()
        roiBgr.release()
    }

    private data class BgAnalysis(
        val type: BubbleType,
        val medianBgColor: Int,
        val dominantTextColor: Int,
        val bgLab: DoubleArray,
        val labStdTotal: Double
    )

    private fun analyzeBubbleBackground(
        roiBgr: Mat,
        roiLab: Mat,
        bubble: DetectedBubble,
        rx1: Int,
        ry1: Int
    ): BgAnalysis {
        val h = roiBgr.rows()
        val w = roiBgr.cols()

        // Create exclusion mask covering inner text line boxes
        val textZone = Mat.zeros(h, w, CvType.CV_8UC1)
        for (line in bubble.lines) {
            val lx1 = (line.left - rx1 - 2).coerceIn(0, w - 1)
            val ly1 = (line.top - ry1 - 2).coerceIn(0, h - 1)
            val lx2 = (line.right - rx1 + 2).coerceIn(lx1 + 1, w)
            val ly2 = (line.bottom - ry1 + 2).coerceIn(ly1 + 1, h)
            Imgproc.rectangle(
                textZone,
                Point(lx1.toDouble(), ly1.toDouble()),
                Point(lx2.toDouble(), ly2.toDouble()),
                Scalar(255.0),
                -1
            )
        }

        // Sample border ring + gaps around lines (background candidates)
        val bgSamplesL = ArrayList<Double>()
        val bgSamplesA = ArrayList<Double>()
        val bgSamplesB = ArrayList<Double>()
        val bgR = ArrayList<Int>()
        val bgG = ArrayList<Int>()
        val bgB = ArrayList<Int>()

        val step = max(1, (w * h) / 4500)
        var counter = 0
        val borderBand = max(3, min(8, min(w, h) / 10))
        val labBuf = ByteArray(3)
        val bgrBuf = ByteArray(3)

        for (y in 0 until h) {
            val onBorder = y < borderBand || y >= h - borderBand
            for (x in 0 until w) {
                val isBgCandidate = onBorder || x < borderBand || x >= w - borderBand || textZone.get(y, x)[0] < 128.0
                if (!isBgCandidate) continue
                if (counter++ % step != 0) continue

                roiLab.get(y, x, labBuf)
                roiBgr.get(y, x, bgrBuf)
                bgSamplesL.add((labBuf[0].toInt() and 0xFF).toDouble())
                bgSamplesA.add((labBuf[1].toInt() and 0xFF).toDouble())
                bgSamplesB.add((labBuf[2].toInt() and 0xFF).toDouble())
                bgB.add(bgrBuf[0].toInt() and 0xFF)
                bgG.add(bgrBuf[1].toInt() and 0xFF)
                bgR.add(bgrBuf[2].toInt() and 0xFF)
            }
        }

        if (bgSamplesL.size < 16) {
            // Fallback to pure white if degenerate box
            textZone.release()
            return BgAnalysis(
                type = BubbleType.SOLID_WHITE,
                medianBgColor = Color.WHITE,
                dominantTextColor = Color.rgb(18, 18, 20),
                bgLab = doubleArrayOf(255.0, 128.0, 128.0),
                labStdTotal = 0.0
            )
        }

        val medL = median(bgSamplesL)
        val medA = median(bgSamplesA)
        val medB = median(bgSamplesB)
        val medR = medianInt(bgR)
        val medG = medianInt(bgG)
        val medBlue = medianInt(bgB)

        val stdL = stdDev(bgSamplesL, medL)
        val stdA = stdDev(bgSamplesA, medA)
        val stdB = stdDev(bgSamplesB, medB)
        val labStdTotal = sqrt(stdL * stdL + stdA * stdA + stdB * stdB)

        // Check p90 - p10 brightness range (detects gradients that have modest std but clear shift!)
        val sortedL = bgSamplesL.sorted()
        val p10 = sortedL[(sortedL.size * 0.10).toInt().coerceIn(0, sortedL.size - 1)]
        val p90 = sortedL[(sortedL.size * 0.90).toInt().coerceIn(0, sortedL.size - 1)]
        val brightnessSpread = p90 - p10

        val chroma = hypot(medA - 128.0, medB - 128.0)

        // Strict classification: ONLY pure solid white or pure solid black get flat mask!
        // Any tint, multi-color, gradient, texture, or art background gets REAL OpenCV inpainting!
        val isPureWhite = medL >= 232.0 && chroma <= 11.0 && labStdTotal <= 9.5 && brightnessSpread <= 20.0
        val isPureBlack = medL <= 34.0 && chroma <= 11.0 && labStdTotal <= 9.5 && brightnessSpread <= 20.0

        val bubbleType = when {
            isPureWhite -> BubbleType.SOLID_WHITE
            isPureBlack -> BubbleType.SOLID_BLACK
            else -> BubbleType.GRADIENT_OR_COMPLEX
        }

        // Sample dominant text ink color inside text boxes (strongest ΔE pixels from bgLab)
        val inkColor = sampleTextInkColor(roiBgr, roiLab, textZone, medL, medA, medB, bubbleType)
        textZone.release()

        return BgAnalysis(
            type = bubbleType,
            medianBgColor = Color.rgb(medR, medG, medBlue),
            dominantTextColor = inkColor,
            bgLab = doubleArrayOf(medL, medA, medB),
            labStdTotal = labStdTotal
        )
    }

    private fun sampleTextInkColor(
        roiBgr: Mat,
        roiLab: Mat,
        textZone: Mat,
        bgL: Double,
        bgA: Double,
        bgB: Double,
        type: BubbleType
    ): Int {
        val h = roiBgr.rows()
        val w = roiBgr.cols()
        data class Px(val dist: Double, val r: Int, val g: Int, val b: Int)
        val candidates = ArrayList<Px>()
        val labBuf = ByteArray(3)
        val bgrBuf = ByteArray(3)
        val stride = max(1, (w * h) / 3000)
        var c = 0
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (textZone.get(y, x)[0] < 128.0) continue
                if (c++ % stride != 0) continue
                roiLab.get(y, x, labBuf)
                val l = (labBuf[0].toInt() and 0xFF).toDouble()
                val a = (labBuf[1].toInt() and 0xFF).toDouble()
                val b = (labBuf[2].toInt() and 0xFF).toDouble()
                val d = sqrt((l - bgL).pow(2) + (a - bgA).pow(2) + (b - bgB).pow(2))
                if (d > 40.0) {
                    roiBgr.get(y, x, bgrBuf)
                    candidates.add(Px(d, bgrBuf[2].toInt() and 0xFF, bgrBuf[1].toInt() and 0xFF, bgrBuf[0].toInt() and 0xFF))
                }
            }
        }
        if (candidates.size < 8) {
            return if (type == BubbleType.SOLID_BLACK || bgL < 128.0) Color.WHITE else Color.rgb(18, 18, 22)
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
     * Multi-cue stroke-level text mask inside OCR line boxes:
     * Combines Lab ΔE vs local smooth background estimate (handles gradients!),
     * TopHat (light text) + BlackHat (dark text), and adaptive thresholding.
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

        // Constraint region: slightly padded OCR line polygons (never erases distant bubble outline!)
        val allowedMask = Mat.zeros(h, w, CvType.CV_8UC1)
        val linePad = if (analysis.type == BubbleType.GRADIENT_OR_COMPLEX) 5 else 4
        for (line: LineBox in bubble.lines) {
            if (line.polygon.size >= 3) {
                val pts = line.polygon.map { (px, py) ->
                    Point(
                        (px - rx1).toDouble().coerceIn(0.0, (w - 1).toDouble()),
                        (py - ry1).toDouble().coerceIn(0.0, (h - 1).toDouble())
                    )
                }
                val mop = MatOfPoint(*pts.toTypedArray())
                Imgproc.fillPoly(allowedMask, listOf(mop), Scalar(255.0))
                mop.release()
                // Mildly expand polygon to capture italic descenders & colored outlines
                val expandK = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(linePad * 2.0 + 1, linePad * 2.0 + 1))
                val temp = Mat()
                Imgproc.dilate(allowedMask, temp, expandK)
                temp.copyTo(allowedMask)
                expandK.release(); temp.release()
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

        if (analysis.type == BubbleType.SOLID_WHITE || analysis.type == BubbleType.SOLID_BLACK) {
            // Compute exact Lab distance from solid bubble color
            val labDiff = Mat()
            val bgScalar = Scalar(analysis.bgLab[0], analysis.bgLab[1], analysis.bgLab[2])
            val bgMat = Mat(roiLab.size(), roiLab.type(), bgScalar)
            Core.absdiff(roiLab, bgMat, labDiff)
            val ch = ArrayList<Mat>(3)
            Core.split(labDiff, ch)
            val dist = Mat()
            // Weighted Euclidean approximation
            Core.addWeighted(ch[0], 1.0, ch[1], 0.9, 0.0, dist)
            Core.addWeighted(dist, 1.0, ch[2], 0.9, 0.0, dist)
            Imgproc.threshold(dist, rawMask, 24.0, 255.0, Imgproc.THRESH_BINARY)
            bgMat.release(); labDiff.release(); dist.release(); ch.forEach { it.release() }
        } else {
            // === GRADIENT / MULTI-COLOR STROKE EXTRACTION ===
            // 1. Estimate smooth local background with large median + Gaussian blur
            //    This tracks multi-color gradients accurately without catching the text letters!
            val bgEst = Mat()
            val kSize = (min(w, h) / 4).coerceIn(15, 35)
            val oddK = if (kSize % 2 == 0) kSize + 1 else kSize
            Imgproc.medianBlur(roiLab, bgEst, oddK)
            Imgproc.GaussianBlur(bgEst, bgEst, Size(15.0, 15.0), 0.0)

            val diff = Mat()
            Core.absdiff(roiLab, bgEst, diff)
            val ch = ArrayList<Mat>(3)
            Core.split(diff, ch)
            val deltaE = Mat()
            Core.addWeighted(ch[0], 1.0, ch[1], 1.15, 0.0, deltaE)
            Core.addWeighted(deltaE, 1.0, ch[2], 1.15, 0.0, deltaE)

            val deltaMask = Mat()
            Imgproc.threshold(deltaE, deltaMask, 26.0, 255.0, Imgproc.THRESH_BINARY)

            // 2. Morphological Top-Hat (bright strokes on dark gradient) & Black-Hat (dark strokes on light gradient)
            val morphK = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(15.0, 15.0))
            val topHat = Mat()
            val blackHat = Mat()
            Imgproc.morphologyEx(gray, topHat, Imgproc.MORPH_TOPHAT, morphK)
            Imgproc.morphologyEx(gray, blackHat, Imgproc.MORPH_BLACKHAT, morphK)

            val topMask = Mat()
            val blackMask = Mat()
            Imgproc.threshold(topHat, topMask, 32.0, 255.0, Imgproc.THRESH_BINARY)
            Imgproc.threshold(blackHat, blackMask, 32.0, 255.0, Imgproc.THRESH_BINARY)

            Core.bitwise_or(deltaMask, topMask, rawMask)
            Core.bitwise_or(rawMask, blackMask, rawMask)

            bgEst.release(); diff.release(); deltaE.release(); deltaMask.release()
            morphK.release(); topHat.release(); blackHat.release()
            topMask.release(); blackMask.release()
            ch.forEach { it.release() }
        }

        // Restrict strictly to allowed OCR line zones
        val constrained = Mat()
        Core.bitwise_and(rawMask, allowedMask, constrained)

        // Dilate slightly to swallow anti-aliased halos, colored strokes & shadows around letters
        val dilateSize = if (analysis.type == BubbleType.GRADIENT_OR_COMPLEX) 7.0 else 5.0
        val dilateKernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(dilateSize, dilateSize))
        val dilated = Mat()
        Imgproc.dilate(constrained, dilated, dilateKernel)

        // Close tiny interior holes inside hollow/broken letters
        val closeKernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(5.0, 5.0))
        val closed = Mat()
        Imgproc.morphologyEx(dilated, closed, Imgproc.MORPH_CLOSE, closeKernel)

        // Keep strictly inside slightly expanded allowed zone
        val outerSafety = Mat()
        val safetyK = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(5.0, 5.0))
        Imgproc.dilate(allowedMask, outerSafety, safetyK)
        Core.bitwise_and(closed, outerSafety, closed)

        gray.release(); rawMask.release(); allowedMask.release()
        constrained.release(); dilateKernel.release(); dilated.release()
        closeKernel.release(); safetyK.release(); outerSafety.release()
        return closed
    }

    /** Fallback if native OpenCV fails to load on an exotic ABI */
    private fun classifyAndCleanFallback(bitmap: Bitmap, bubble: DetectedBubble) {
        val w = bitmap.width
        val h = bitmap.height
        val x1 = bubble.left.coerceIn(0, w - 1)
        val y1 = bubble.top.coerceIn(0, h - 1)
        val x2 = bubble.right.coerceIn(x1 + 1, w)
        val y2 = bubble.bottom.coerceIn(y1 + 1, h)
        val borderColors = mutableListOf<Int>()
        for (x in x1 until x2 step max(1, (x2 - x1) / 20)) {
            borderColors.add(bitmap.getPixel(x, max(0, y1 - 3)))
            borderColors.add(bitmap.getPixel(x, min(h - 1, y2 + 3)))
        }
        val medR = medianInt(borderColors.map { Color.red(it) })
        val medG = medianInt(borderColors.map { Color.green(it) })
        val medB = medianInt(borderColors.map { Color.blue(it) })
        val avg = (medR + medG + medB) / 3
        bubble.backgroundColor = Color.rgb(medR, medG, medB)
        bubble.bubbleType = if (avg > 210) BubbleType.SOLID_WHITE else BubbleType.SOLID_BLACK
        bubble.textColor = if (avg > 128) Color.rgb(18, 18, 22) else Color.WHITE

        // Simple bilinear border-color fill interpolation (handles basic gradients)
        for (y in y1 until y2) {
            val ty = (y - y1).toFloat() / (y2 - y1).coerceAtLeast(1)
            val leftCol = bitmap.getPixel(max(0, x1 - 2), y)
            val rightCol = bitmap.getPixel(min(w - 1, x2 + 2), y)
            for (x in x1 until x2) {
                val tx = (x - x1).toFloat() / (x2 - x1).coerceAtLeast(1)
                val topCol = bitmap.getPixel(x, max(0, y1 - 2))
                val botCol = bitmap.getPixel(x, min(h - 1, y2 + 2))
                val r = ((Color.red(leftCol) * (1 - tx) + Color.red(rightCol) * tx) * 0.5f +
                    (Color.red(topCol) * (1 - ty) + Color.red(botCol) * ty) * 0.5f).toInt()
                val g = ((Color.green(leftCol) * (1 - tx) + Color.green(rightCol) * tx) * 0.5f +
                    (Color.green(topCol) * (1 - ty) + Color.green(botCol) * ty) * 0.5f).toInt()
                val b = ((Color.blue(leftCol) * (1 - tx) + Color.blue(rightCol) * tx) * 0.5f +
                    (Color.blue(topCol) * (1 - ty) + Color.blue(botCol) * ty) * 0.5f).toInt()
                bitmap.setPixel(x, y, Color.rgb(r, g, b))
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

    private fun stdDev(values: List<Double>, mean: Double): Double {
        if (values.size <= 1) return 0.0
        val v = values.sumOf { (it - mean) * (it - mean) } / values.size
        return sqrt(v)
    }
}
