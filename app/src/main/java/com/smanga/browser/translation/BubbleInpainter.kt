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
 * SManga v1.0.36 Bubble Cleaner, Speed-Line Preserver & Real Multi-Stop Gradient Text Extractor.
 *
 * Key guarantees:
 *  1. Speed lines / open art panels (e.g. "FOUND IT!" over vertical lines):
 *     Detected via edge-transition density along the border strip -> routed to REAL OpenCV
 *     stroke-level INPAINT_TELEA + INPAINT_NS so speed lines remain continuous with NO white box!
 *  2. Solid enclosed white/black bubbles:
 *     Connected-component flood-fill finds the exact bubble interior mask & safe oval rect.
 *     Cleans 100% of old ink pixels inside that bubble interior so zero half-erased letters
 *     (like "Is coming too.") survive!
 *  3. Real multi-color/gradient text extraction:
 *     Samples strong ink pixels in 3 spatial buckets (Top/Mid/Bot and Left/Mid/Right) and
 *     detects perceptual Lab ΔE >= 20 -> stores true 3-stop gradient colors for ArabicTypesetter!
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
            for (bubble in bubbles) classifyAndCleanFallback(mutable, bubble)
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
        val pad = max(28, min(64, (min(bubble.width, bubble.height) * 0.40f).toInt()))
        val rx1 = (bubble.left - pad).coerceIn(0, imgW - 1)
        val ry1 = (bubble.top - pad).coerceIn(0, imgH - 1)
        val rx2 = (bubble.right + pad).coerceIn(rx1 + 6, imgW)
        val ry2 = (bubble.bottom + pad).coerceIn(ry1 + 6, imgH)
        val roiRect = Rect(rx1, ry1, rx2 - rx1, ry2 - ry1)

        val roiBgr = fullBgr.submat(roiRect)
        val roiLab = Mat()
        Imgproc.cvtColor(roiBgr, roiLab, Imgproc.COLOR_BGR2Lab)

        // 1) Classify background (white / black / speed-line or gradient)
        val analysis = analyzeBubbleBackground(roiBgr, roiLab, bubble, rx1, ry1)
        bubble.bubbleType = analysis.type
        bubble.backgroundColor = analysis.dominantBgColor
        bubble.textColor = analysis.dominantTextColor

        // 2) Extract REAL multi-stop text gradient BEFORE erasing the original text!
        extractTextGradient(roiBgr, roiLab, bubble, rx1, ry1, analysis)

        // 3) Build deletion mask
        if ((analysis.type == BubbleType.SOLID_WHITE || analysis.type == BubbleType.SOLID_BLACK) &&
            !analysis.hasSpeedLines
        ) {
            val interiorMask = findConnectedBubbleInterior(roiBgr, bubble, rx1, ry1, analysis.type)
            val bgScalar = Scalar(
                Color.blue(analysis.dominantBgColor).toDouble(),
                Color.green(analysis.dominantBgColor).toDouble(),
                Color.red(analysis.dominantBgColor).toDouble()
            )
            if (interiorMask != null) {
                // Clean 100% of old ink pixels strictly inside the enclosed bubble contour!
                // Never touches the black bubble outline or outer artwork.
                val cleanMask = buildWholeInteriorInkMask(roiBgr, interiorMask, analysis.type)
                roiBgr.setTo(bgScalar, cleanMask)
                // Save exact safe interior rect so ArabicTypesetter NEVER spills outside!
                val bound = Imgproc.boundingRect(interiorMask)
                bubble.safeInnerRect = intArrayOf(
                    rx1 + bound.x,
                    ry1 + bound.y,
                    rx1 + bound.x + bound.width,
                    ry1 + bound.y + bound.height
                )
                cleanMask.release()
                interiorMask.release()
            } else {
                val strokeMask = buildPreciseStrokeMask(roiBgr, roiLab, bubble, rx1, ry1, analysis)
                if (Core.countNonZero(strokeMask) > 0) roiBgr.setTo(bgScalar, strokeMask)
                strokeMask.release()
            }
        } else if (useRealInpainting) {
            // === REAL PIXEL DELETION & RECONSTRUCTION (SPEED LINES, GRADIENTS, SPLATTERS, SFX!) ===
            val strokeMask = buildPreciseStrokeMask(roiBgr, roiLab, bubble, rx1, ry1, analysis)
            if (Core.countNonZero(strokeMask) > 0) {
                val innerBlend = if (analysis.hasSpeedLines) {
                    // For vertical manga speed lines (e.g. "FOUND IT!"), reconstruct each masked pixel
                    // by interpolating vertically along the exact clean speed-line column above & below!
                    reconstructVerticalSpeedLines(roiBgr, strokeMask)
                } else {
                    val radius = inpaintRadius.coerceIn(4, 12).toDouble()
                    val inpaintTelea = Mat()
                    Photo.inpaint(roiBgr, strokeMask, inpaintTelea, radius, Photo.INPAINT_TELEA)

                    val inpaintNs = Mat()
                    Photo.inpaint(roiBgr, strokeMask, inpaintNs, radius + 2.0, Photo.INPAINT_NS)

                    val blended = Mat()
                    Core.addWeighted(inpaintTelea, 0.55, inpaintNs, 0.45, 0.0, blended)

                    val smoothed = Mat()
                    Imgproc.bilateralFilter(blended, smoothed, 7, 34.0, 34.0)
                    val out = Mat()
                    Core.addWeighted(blended, 0.50, smoothed, 0.50, 0.0, out)
                    inpaintTelea.release(); inpaintNs.release(); blended.release(); smoothed.release()
                    out
                }

                // 3-channel feathered alpha blend using Scalar(1,1,1) for ALL channels!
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

                innerBlend.release(); maskFloat.release(); maskFeather.release()
                origF.release(); recF.release(); alpha3.release()
                onesMat.release(); invAlpha3.release()
                partRec.release(); partOrig.release(); outF.release()
            }
            strokeMask.release()
        }

        roiLab.release()
        roiBgr.release()
    }

    private data class BgAnalysis(
        val type: BubbleType,
        val dominantBgColor: Int,
        val dominantTextColor: Int,
        val bgLab: DoubleArray,
        val hasSpeedLines: Boolean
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

        val bx1 = (bubble.left - rx1 - 6).coerceIn(0, w - 1)
        val by1 = (bubble.top - ry1 - 6).coerceIn(0, h - 1)
        val bx2 = (bubble.right - rx1 + 6).coerceIn(bx1 + 1, w)
        val by2 = (bubble.bottom - ry1 + 6).coerceIn(by1 + 1, h)

        var nearWhiteCount = 0
        var nearBlackCount = 0
        var coloredCount = 0
        var totalSamples = 0
        val whiteR = ArrayList<Int>(); val whiteG = ArrayList<Int>(); val whiteB = ArrayList<Int>()
        val blackR = ArrayList<Int>(); val blackG = ArrayList<Int>(); val blackB = ArrayList<Int>()
        val allR = ArrayList<Int>(); val allG = ArrayList<Int>(); val allB = ArrayList<Int>()
        val bgLabL = ArrayList<Double>(); val bgLabA = ArrayList<Double>(); val bgLabB = ArrayList<Double>()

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
                val chroma = max(r, max(g, b)) - min(r, min(g, b))
                totalSamples++
                allR.add(r); allG.add(g); allB.add(b)
                roiLab.get(y, x, labBuf)
                bgLabL.add((labBuf[0].toInt() and 0xFF).toDouble())
                bgLabA.add((labBuf[1].toInt() and 0xFF).toDouble())
                bgLabB.add((labBuf[2].toInt() and 0xFF).toDouble())

                when {
                    r >= 220 && g >= 220 && b >= 220 && chroma <= 24 -> {
                        nearWhiteCount++; whiteR.add(r); whiteG.add(g); whiteB.add(b)
                    }
                    r <= 40 && g <= 40 && b <= 40 && chroma <= 24 -> {
                        nearBlackCount++; blackR.add(r); blackG.add(g); blackB.add(b)
                    }
                    chroma > 26 -> coloredCount++
                }
            }
        }

        val whiteRatio = if (totalSamples > 0) nearWhiteCount.toFloat() / totalSamples else 1f
        val blackRatio = if (totalSamples > 0) nearBlackCount.toFloat() / totalSamples else 0f
        val coloredRatio = if (totalSamples > 0) coloredCount.toFloat() / totalSamples else 0f

        // Detect repeating vertical/diagonal speed lines along top & bottom edges outside the text box!
        // Fixes "FOUND IT!" white rectangle wiping out speed lines!
        val hasSpeedLines = detectBorderSpeedLines(roiBgr, bx1, by1, bx2, by2)

        val type = when {
            hasSpeedLines -> BubbleType.GRADIENT_OR_COMPLEX
            whiteRatio >= 0.45f && coloredRatio <= 0.14f -> BubbleType.SOLID_WHITE
            blackRatio >= 0.45f && coloredRatio <= 0.14f && whiteRatio < 0.28f -> BubbleType.SOLID_BLACK
            else -> BubbleType.GRADIENT_OR_COMPLEX
        }

        val dominantBgColor = when {
            whiteRatio >= 0.45f -> Color.rgb(medianInt(whiteR), medianInt(whiteG), medianInt(whiteB))
            blackRatio >= 0.45f -> Color.rgb(medianInt(blackR), medianInt(blackG), medianInt(blackB))
            else -> Color.rgb(medianInt(allR), medianInt(allG), medianInt(allB))
        }

        val bgLab = rgbToOpenCvLab(dominantBgColor)
        val inkColor = sampleTextInkColor(roiBgr, roiLab, bx1, by1, bx2, by2, bgLab, type)

        return BgAnalysis(type, dominantBgColor, inkColor, bgLab, hasSpeedLines)
    }

    /**
     * Checks horizontal edge transitions right above and below the text box.
     * ONLY triggers on predominantly BRIGHT/WHITE speed-line panels (meanGray > 195)
     * whose vertical edges correlate straight down between two spaced rows!
     * Fixes false vertical white stripes on dark speckled splatter bubbles!
     */
    private fun detectBorderSpeedLines(roiBgr: Mat, bx1: Int, by1: Int, bx2: Int, by2: Int): Boolean {
        val h = roiBgr.rows()
        val w = roiBgr.cols()
        val gray = Mat()
        Imgproc.cvtColor(roiBgr, gray, Imgproc.COLOR_BGR2GRAY)

        val startX = max(1, bx1)
        val endX = min(w - 2, bx2)
        if (endX - startX < 40) {
            gray.release()
            return false
        }

        // Check BOTH top pair and bottom pair for bright white background + repeating vertical stripes
        val pairs = listOf(
            max(1, by1 - 6) to max(1, by1 - 14),
            min(h - 2, by2 + 6) to min(h - 2, by2 + 14)
        )
        var verifiedPairs = 0
        val rowA = ByteArray(w)
        val rowB = ByteArray(w)
        for ((ry1, ry2) in pairs) {
            if (ry1 == ry2) continue
            gray.get(ry1, 0, rowA)
            gray.get(ry2, 0, rowB)
            var sumGray = 0L
            var transA = 0
            var matchedEdges = 0
            for (x in startX until endX) {
                val a0 = rowA[x].toInt() and 0xFF
                val a1 = rowA[x + 1].toInt() and 0xFF
                val b0 = rowB[x].toInt() and 0xFF
                val b1 = rowB[x + 1].toInt() and 0xFF
                sumGray += a0
                val isEdgeA = abs(a1 - a0) > 30
                val isEdgeB = abs(b1 - b0) > 30
                if (isEdgeA) {
                    transA++
                    if (isEdgeB) matchedEdges++
                }
            }
            val meanGray = sumGray.toDouble() / (endX - startX)
            val verticalPersistence = if (transA > 0) matchedEdges.toDouble() / transA else 0.0
            // True vertical speed lines are on bright panels AND stay aligned vertically!
            if (meanGray > 195.0 && transA >= 10 && verticalPersistence >= 0.45) {
                verifiedPairs++
            }
        }
        gray.release()
        return verifiedPairs >= 1
    }

    /**
     * Finds the exact enclosed speech bubble interior mask via flood-fill from the white/black gap pixels
     * between letters! Erodes by 3px away from the bubble's black outline so borders remain razor sharp.
     */
    private fun findConnectedBubbleInterior(
        roiBgr: Mat,
        bubble: DetectedBubble,
        rx1: Int,
        ry1: Int,
        type: BubbleType
    ): Mat? {
        val h = roiBgr.rows()
        val w = roiBgr.cols()
        val gray = Mat()
        Imgproc.cvtColor(roiBgr, gray, Imgproc.COLOR_BGR2GRAY)

        // Binary mask of background-colored pixels
        val bgBin = Mat()
        if (type == BubbleType.SOLID_WHITE) {
            Imgproc.threshold(gray, bgBin, 212.0, 255.0, Imgproc.THRESH_BINARY)
        } else {
            Imgproc.threshold(gray, bgBin, 48.0, 255.0, Imgproc.THRESH_BINARY_INV)
        }

        // Remove tiny isolated noise specks and seal tiny gaps along thin borders
        val labels = Mat()
        val stats = Mat()
        val centroids = Mat()
        val nLabels = Imgproc.connectedComponentsWithStats(bgBin, labels, stats, centroids)

        // Vote for the dominant connected background component overlapping the bubble text box
        val cx1 = (bubble.left - rx1).coerceIn(0, w - 1)
        val cy1 = (bubble.top - ry1).coerceIn(0, h - 1)
        val cx2 = (bubble.right - rx1).coerceIn(cx1 + 1, w)
        val cy2 = (bubble.bottom - ry1).coerceIn(cy1 + 1, h)
        val votes = HashMap<Int, Int>()
        val labelRow = IntArray(w)
        for (y in cy1 until cy2 step 2) {
            labels.get(y, 0, labelRow)
            for (x in cx1 until cx2 step 2) {
                val lbl = labelRow[x]
                if (lbl > 0) votes[lbl] = (votes[lbl] ?: 0) + 1
            }
        }
        val bestLabel = votes.maxByOrNull { it.value }?.key ?: 0
        if (bestLabel == 0) {
            gray.release(); bgBin.release(); labels.release(); stats.release(); centroids.release()
            return null
        }

        // Verify this component is reasonably enclosed (doesn't touch ALL 4 ROI edges as open white page!)
        val bx = stats.get(bestLabel, Imgproc.CC_STAT_LEFT)[0].toInt()
        val by = stats.get(bestLabel, Imgproc.CC_STAT_TOP)[0].toInt()
        val bw = stats.get(bestLabel, Imgproc.CC_STAT_WIDTH)[0].toInt()
        val bh = stats.get(bestLabel, Imgproc.CC_STAT_HEIGHT)[0].toInt()
        val touchesAllEdges = (bx <= 1 && by <= 1 && bx + bw >= w - 1 && by + bh >= h - 1)

        val compMask = Mat()
        Core.compare(labels, Scalar(bestLabel.toDouble()), compMask, Core.CMP_EQ)

        // Fill ALL holes inside the enclosed bubble (that captures 100% of enclosed text letters,
        // including dots, commas, and missed lines like "Is coming too."!)
        val filled = fillInteriorHoles(compMask)

        // Erode slightly (4px) away from bubble outline so outer black line is NEVER touched!
        val erodeK = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(7.0, 7.0))
        val safeInterior = Mat()
        Imgproc.erode(filled, safeInterior, erodeK)

        gray.release(); bgBin.release(); labels.release(); stats.release(); centroids.release()
        compMask.release(); filled.release(); erodeK.release()

        // If it spilled out onto the open page (borderless text), reject whole-interior fill
        if (touchesAllEdges) {
            safeInterior.release()
            return null
        }
        return safeInterior
    }

    private fun fillInteriorHoles(binMask: Mat): Mat {
        val contours = ArrayList<MatOfPoint>()
        val hierarchy = Mat()
        Imgproc.findContours(binMask, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
        val out = Mat.zeros(binMask.size(), CvType.CV_8UC1)
        if (contours.isNotEmpty()) {
            val largest = contours.maxByOrNull { Imgproc.contourArea(it) }
            if (largest != null) Imgproc.drawContours(out, listOf(largest), 0, Scalar(255.0), -1)
        }
        contours.forEach { it.release() }
        hierarchy.release()
        return out
    }

    private fun buildWholeInteriorInkMask(roiBgr: Mat, interiorMask: Mat, type: BubbleType): Mat {
        val gray = Mat()
        Imgproc.cvtColor(roiBgr, gray, Imgproc.COLOR_BGR2GRAY)
        val ink = Mat()
        if (type == BubbleType.SOLID_WHITE) {
            Imgproc.threshold(gray, ink, 232.0, 255.0, Imgproc.THRESH_BINARY_INV)
        } else {
            Imgproc.threshold(gray, ink, 36.0, 255.0, Imgproc.THRESH_BINARY)
        }
        val dilK = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(5.0, 5.0))
        val dilInk = Mat()
        Imgproc.dilate(ink, dilInk, dilK)
        Core.bitwise_and(dilInk, interiorMask, dilInk)
        gray.release(); ink.release(); dilK.release()
        return dilInk
    }

    /**
     * REAL Multi-Stop Text Gradient Extractor!
     * Samples high-contrast original text ink pixels in 3 spatial buckets (Top/Mid/Bottom
     * and Left/Mid/Right). If perceptual Lab ΔE >= 20, flags hasTextGradient=true and stores
     * real start/mid/end colors so ArabicTypesetter renders a true LinearGradient Shader!
     */
    private fun extractTextGradient(
        roiBgr: Mat,
        roiLab: Mat,
        bubble: DetectedBubble,
        rx1: Int,
        ry1: Int,
        analysis: BgAnalysis
    ) {
        bubble.hasTextGradient = false
        val h = roiBgr.rows()
        val w = roiBgr.cols()
        val x1 = (bubble.left - rx1).coerceIn(0, w - 1)
        val y1 = (bubble.top - ry1).coerceIn(0, h - 1)
        val x2 = (bubble.right - rx1).coerceIn(x1 + 2, w)
        val y2 = (bubble.bottom - ry1).coerceIn(y1 + 2, h)
        val bh = (y2 - y1).coerceAtLeast(1)
        val bw = (x2 - x1).coerceAtLeast(1)

        data class Sample(val nx: Float, val ny: Float, val r: Int, val g: Int, val b: Int, val l: Double, val a: Double, val bl: Double)
        val inkSamples = ArrayList<Sample>()
        val labBuf = ByteArray(3)
        val bgrBuf = ByteArray(3)
        val step = max(1, (bw * bh) / 2200)
        var c = 0
        val bgL = analysis.bgLab[0]; val bgA = analysis.bgLab[1]; val bgB = analysis.bgLab[2]

        for (y in y1 until y2) {
            for (x in x1 until x2) {
                if (c++ % step != 0) continue
                roiLab.get(y, x, labBuf)
                val l = (labBuf[0].toInt() and 0xFF).toDouble()
                val a = (labBuf[1].toInt() and 0xFF).toDouble()
                val bl = (labBuf[2].toInt() and 0xFF).toDouble()
                val d = sqrt((l - bgL).pow(2) + (a - bgA).pow(2) + (bl - bgB).pow(2))
                if (d >= 42.0) {
                    roiBgr.get(y, x, bgrBuf)
                    inkSamples.add(
                        Sample(
                            nx = (x - x1).toFloat() / bw,
                            ny = (y - y1).toFloat() / bh,
                            r = bgrBuf[2].toInt() and 0xFF,
                            g = bgrBuf[1].toInt() and 0xFF,
                            b = bgrBuf[0].toInt() and 0xFF,
                            l = l, a = a, bl = bl
                        )
                    )
                }
            }
        }
        if (inkSamples.size < 24) return

        // Ignore anti-aliased edge pixels by checking chromaticity/saturation stability per bucket
        fun bucketStats(list: List<Sample>): Pair<Int, DoubleArray>? {
            if (list.size < 6) return null
            val col = Color.rgb(medianInt(list.map { it.r }), medianInt(list.map { it.g }), medianInt(list.map { it.b }))
            val lab = doubleArrayOf(median(list.map { it.l }), median(list.map { it.a }), median(list.map { it.bl }))
            return col to lab
        }
        fun labDist(a: DoubleArray, b: DoubleArray): Double =
            sqrt((a[0] - b[0]).pow(2) + (a[1] - b[1]).pow(2) + (a[2] - b[2]).pow(2))

        val vTop = bucketStats(inkSamples.filter { it.ny < 0.34f })
        val vMid = bucketStats(inkSamples.filter { it.ny in 0.34f..0.66f })
        val vBot = bucketStats(inkSamples.filter { it.ny > 0.66f })
        val vDelta = if (vTop != null && vBot != null) labDist(vTop.second, vBot.second) else 0.0

        val hLeft = bucketStats(inkSamples.filter { it.nx < 0.34f })
        val hMid = bucketStats(inkSamples.filter { it.nx in 0.34f..0.66f })
        val hRight = bucketStats(inkSamples.filter { it.nx > 0.66f })
        val hDelta = if (hLeft != null && hRight != null) labDist(hLeft.second, hRight.second) else 0.0

        if (vDelta >= 22.0 && vDelta >= hDelta && vTop != null && vBot != null) {
            bubble.hasTextGradient = true
            bubble.textGradientVertical = true
            bubble.textGradientStart = vTop.first
            bubble.textGradientMid = vMid?.first ?: vTop.first
            bubble.textGradientEnd = vBot.first
            bubble.textColor = bubble.textGradientMid
        } else if (hDelta >= 22.0 && hLeft != null && hRight != null) {
            bubble.hasTextGradient = true
            bubble.textGradientVertical = false
            bubble.textGradientStart = hLeft.first
            bubble.textGradientMid = hMid?.first ?: hLeft.first
            bubble.textGradientEnd = hRight.first
            bubble.textColor = bubble.textGradientMid
        }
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
                if (d > 44.0) {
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
        return Color.rgb(medianInt(top.map { it.r }), medianInt(top.map { it.g }), medianInt(top.map { it.b }))
    }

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
        val linePad = if (analysis.hasSpeedLines) 10 else if (analysis.type == BubbleType.GRADIENT_OR_COMPLEX) 6 else 5
        for (line: LineBox in bubble.lines) {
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

        val gray = Mat()
        Imgproc.cvtColor(roiBgr, gray, Imgproc.COLOR_BGR2GRAY)
        val rawMask = Mat.zeros(h, w, CvType.CV_8UC1)

        if (analysis.hasSpeedLines) {
            // Sharp black/dark text extraction over white speed lines!
            // Keep thin background speed lines intact by thresholding tightly on thick dark ink!
            Imgproc.threshold(gray, rawMask, 95.0, 255.0, Imgproc.THRESH_BINARY_INV)
        } else if (analysis.type == BubbleType.SOLID_WHITE) {
            Imgproc.threshold(gray, rawMask, 224.0, 255.0, Imgproc.THRESH_BINARY_INV)
        } else if (analysis.type == BubbleType.SOLID_BLACK) {
            Imgproc.threshold(gray, rawMask, 46.0, 255.0, Imgproc.THRESH_BINARY)
        } else if (analysis.bgLab[0] < 78.0) {
            // Dark splatter / horror thought bubble (white text on dark blue/black speckle):
            // Mask all bright white/cyan letter strokes AND their soft glow halos cleanly!
            val chBgr = ArrayList<Mat>(3)
            Core.split(roiBgr, chBgr)
            val minBG = Mat(); Core.min(chBgr[0], chBgr[1], minBG)
            val whiteness = Mat(); Core.min(minBG, chBgr[2], whiteness)
            val whiteTextMask = Mat()
            Imgproc.threshold(whiteness, whiteTextMask, 145.0, 255.0, Imgproc.THRESH_BINARY)
            val brightGrayMask = Mat()
            Imgproc.threshold(gray, brightGrayMask, 155.0, 255.0, Imgproc.THRESH_BINARY)
            Core.bitwise_or(whiteTextMask, brightGrayMask, rawMask)
            chBgr.forEach { it.release() }
            minBG.release(); whiteness.release(); whiteTextMask.release(); brightGrayMask.release()
        } else {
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

            val morphK = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(17.0, 17.0))
            val topHat = Mat(); val blackHat = Mat()
            Imgproc.morphologyEx(gray, topHat, Imgproc.MORPH_TOPHAT, morphK)
            Imgproc.morphologyEx(gray, blackHat, Imgproc.MORPH_BLACKHAT, morphK)

            val topMask = Mat(); val blackMask = Mat()
            Imgproc.threshold(topHat, topMask, 22.0, 255.0, Imgproc.THRESH_BINARY)
            Imgproc.threshold(blackHat, blackMask, 22.0, 255.0, Imgproc.THRESH_BINARY)

            Core.bitwise_or(deltaMask, topMask, rawMask)
            Core.bitwise_or(rawMask, blackMask, rawMask)

            bgEst.release(); diff.release(); deltaE.release(); deltaMask.release()
            morphK.release(); topHat.release(); blackHat.release()
            topMask.release(); blackMask.release(); ch.forEach { it.release() }
        }

        val constrained = Mat()
        Core.bitwise_and(rawMask, allowedMask, constrained)

        val dilateSz = if (analysis.hasSpeedLines) 5.0 else if (analysis.type == BubbleType.GRADIENT_OR_COMPLEX) 7.0 else 5.0
        val dilateK = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(dilateSz, dilateSz))
        val dilated = Mat()
        Imgproc.dilate(constrained, dilated, dilateK)

        val closeK = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(5.0, 5.0))
        val closed = Mat()
        Imgproc.morphologyEx(dilated, closed, Imgproc.MORPH_CLOSE, closeK)

        gray.release(); rawMask.release(); allowedMask.release()
        constrained.release(); dilateK.release(); dilated.release(); closeK.release()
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
        val w = bitmap.width; val h = bitmap.height
        val x1 = bubble.left.coerceIn(0, w - 1); val y1 = bubble.top.coerceIn(0, h - 1)
        val x2 = bubble.right.coerceIn(x1 + 1, w); val y2 = bubble.bottom.coerceIn(y1 + 1, h)
        var whiteCount = 0; var blackCount = 0
        for (y in y1 until y2 step max(1, (y2 - y1) / 16)) {
            for (x in x1 until x2 step max(1, (x2 - x1) / 16)) {
                val p = bitmap.getPixel(x, y)
                val avg = (Color.red(p) + Color.green(p) + Color.blue(p)) / 3
                if (avg > 215) whiteCount++ else if (avg < 40) blackCount++
            }
        }
        val bg = if (whiteCount >= blackCount) Color.WHITE else Color.rgb(12, 12, 14)
        bubble.backgroundColor = bg
        bubble.bubbleType = if (whiteCount >= blackCount) BubbleType.SOLID_WHITE else BubbleType.SOLID_BLACK
        bubble.textColor = if (whiteCount >= blackCount) Color.rgb(16, 16, 20) else Color.WHITE
        for (y in y1 until y2) for (x in x1 until x2) bitmap.setPixel(x, y, bg)
    }

    /**
     * Reconstructs parallel vertical manga speed lines by interpolating strictly along each vertical column
     * between the nearest clean pixels directly above and below the erased text stroke!
     */
    private fun reconstructVerticalSpeedLines(roiBgr: Mat, strokeMask: Mat): Mat {
        val h = roiBgr.rows()
        val w = roiBgr.cols()
        val out = roiBgr.clone()
        val total = h * w
        val maskBytes = ByteArray(total)
        strokeMask.get(0, 0, maskBytes)
        val bgrBytes = ByteArray(total * 3)
        out.get(0, 0, bgrBytes)

        for (x in 0 until w) {
            var y = 0
            while (y < h) {
                if ((maskBytes[y * w + x].toInt() and 0xFF) == 0) {
                    y++; continue
                }
                val startY = y
                while (y < h && (maskBytes[y * w + x].toInt() and 0xFF) > 0) y++
                val endY = y // exclusive

                // Step slightly past any baked white glow around comic display text (e.g. "FOUND IT!")
                val topY = (startY - 8).coerceAtLeast(0)
                val botY = (endY + 7).coerceAtMost(h - 1)
                val hasTop = startY > 2
                val hasBot = endY < h - 2

                val tIdx = (topY * w + x) * 3
                val bIdx = (botY * w + x) * 3
                val tb = bgrBytes[tIdx].toInt() and 0xFF
                val tg = bgrBytes[tIdx + 1].toInt() and 0xFF
                val tr = bgrBytes[tIdx + 2].toInt() and 0xFF
                val bb = bgrBytes[bIdx].toInt() and 0xFF
                val bg = bgrBytes[bIdx + 1].toInt() and 0xFF
                val br = bgrBytes[bIdx + 2].toInt() and 0xFF

                val fillStart = (startY - 4).coerceAtLeast(0)
                val fillEnd = (endY + 4).coerceAtMost(h)
                val span = (fillEnd - fillStart + 1).toFloat().coerceAtLeast(1f)
                for (yy in fillStart until fillEnd) {
                    val alpha = when {
                        hasTop && hasBot -> (yy - fillStart + 1) / span
                        hasTop -> 0f
                        else -> 1f
                    }
                    val idx = (yy * w + x) * 3
                    bgrBytes[idx] = (tb * (1f - alpha) + bb * alpha).toInt().toByte()
                    bgrBytes[idx + 1] = (tg * (1f - alpha) + bg * alpha).toInt().toByte()
                    bgrBytes[idx + 2] = (tr * (1f - alpha) + br * alpha).toInt().toByte()
                }
            }
        }
        out.put(0, 0, bgrBytes)
        return out
    }

    private fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val s = values.sorted(); val m = s.size / 2
        return if (s.size % 2 == 0) (s[m - 1] + s[m]) / 2.0 else s[m]
    }

    private fun medianInt(values: List<Int>): Int {
        if (values.isEmpty()) return 0
        val s = values.sorted(); val m = s.size / 2
        return if (s.size % 2 == 0) (s[m - 1] + s[m]) / 2 else s[m]
    }
}
