package com.smanga.browser.translation

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import com.google.gson.Gson
import com.smanga.browser.SMangaApp
import com.smanga.browser.model.DetectedBubble
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.opencv.android.Utils
import org.opencv.core.*
import org.opencv.core.Rect
import org.opencv.imgproc.Imgproc
import java.io.File
import java.io.FileOutputStream
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Nano Banana Numbered Bubble Contact-Sheet Bridge:
 *  - Detects & crops ALL speech bubbles (white, black, AND dark splatter/horror bubbles!)
 *    from manga/manhwa pages and packs them into a single high-resolution numbered grid sheet
 *    with pure magenta (#FF00FF) fiducial separators and dark #1, #2, #3... headers.
 *  - Can send the sheet to:
 *      (A) Gemini App (Nano Banana 2.1 / 3 FREE via user's Google AI Pro plan!) — Bridge Mode
 *      (B) Gemini Vision API (FREE tier AQ./AIza key!) — AiBubbleReader returns exact OCR + Arabic JSON!
 *  - Re-imports the returned Nano Banana edited sheet, aligns/crops every numbered cell,
 *    feathers outer edges, and composites each translated bubble straight back to its exact origin!
 */
class NanoBananaBridge {

    private val gson = Gson()

    data class SheetBubbleSlot(
        val id: Int,
        val sourceKey: String,          // URL (browser) or pageIndex string (reader)
        val origLeft: Int,
        val origTop: Int,
        val origRight: Int,
        val origBottom: Int,
        val cellImgX: Int,              // Exact X of pasted bubble inside contact sheet
        val cellImgY: Int,              // Exact Y of pasted bubble inside contact sheet
        val cellImgW: Int,              // Exact W of pasted bubble inside contact sheet
        val cellImgH: Int               // Exact H of pasted bubble inside contact sheet
    )

    data class ContactSheetSession(
        val sheetWidth: Int,
        val sheetHeight: Int,
        val cols: Int,
        val rows: Int,
        val slots: List<SheetBubbleSlot>,
        val savedSheetPath: String,
        val createdAt: Long = System.currentTimeMillis()
    )

    /**
     * Detects ALL speech bubbles (white enclosed, black enclosed, AND dark splatter bubbles)
     * even when local ML Kit fails to read the stylized/horror text inside!
     */
    fun detectBubbleBoxesOpenCv(bitmap: Bitmap): List<android.graphics.Rect> {
        if (!SMangaApp.instance.openCvReady) return emptyList()
        val rgba = Mat()
        Utils.bitmapToMat(bitmap, rgba)
        val bgr = Mat()
        Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
        val gray = Mat()
        Imgproc.cvtColor(bgr, gray, Imgproc.COLOR_BGR2GRAY)

        val imgW = bgr.cols()
        val imgH = bgr.rows()
        val results = mutableListOf<android.graphics.Rect>()

        // 1) Enclosed bright WHITE speech bubbles (text inside dark border)
        runCatching {
            val white = Mat()
            Imgproc.threshold(gray, white, 222.0, 255.0, Imgproc.THRESH_BINARY)
            val k = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(5.0, 5.0))
            Imgproc.morphologyEx(white, white, Imgproc.MORPH_OPEN, k)
            val contours = ArrayList<MatOfPoint>()
            val hierarchy = Mat()
            Imgproc.findContours(white, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            for (c in contours) {
                val r = Imgproc.boundingRect(c)
                if (isCandidateBubbleRect(r, imgW, imgH)) {
                    // Verify it actually contains dark text strokes inside!
                    val sub = gray.submat(r)
                    val darkBin = Mat()
                    Imgproc.threshold(sub, darkBin, 120.0, 255.0, Imgproc.THRESH_BINARY_INV)
                    val darkCount = Core.countNonZero(darkBin)
                    val ratio = darkCount.toFloat() / max(1, r.width * r.height)
                    darkBin.release()
                    sub.release()
                    if (ratio in 0.025f..0.48f) {
                        results.add(padRect(r, imgW, imgH, 10))
                    }
                }
                c.release()
            }
            white.release(); k.release(); hierarchy.release()
        }

        // 2) Dark splatter / black thought bubbles via bright-white letter-cluster detection
        //    (Immune to dark splatter bubbles touching black backgrounds or dark character hair!)
        runCatching {
            val ch = ArrayList<Mat>(3); Core.split(bgr, ch)
            val m1 = Mat(); Core.min(ch[0], ch[1], m1)
            val whiteness = Mat(); Core.min(m1, ch[2], whiteness)
            val wBin = Mat(); Imgproc.threshold(whiteness, wBin, 195.0, 255.0, Imgproc.THRESH_BINARY)

            // Strip tiny glowing sparkles & giant white page areas
            val labels = Mat(); val stats = Mat(); val centroids = Mat()
            val nLabels = Imgproc.connectedComponentsWithStats(wBin, labels, stats, centroids)
            val keep = BooleanArray(nLabels)
            for (i in 1 until nLabels) {
                val area = stats.get(i, Imgproc.CC_STAT_AREA)[0].toInt()
                val bw = stats.get(i, Imgproc.CC_STAT_WIDTH)[0].toInt()
                val bh = stats.get(i, Imgproc.CC_STAT_HEIGHT)[0].toInt()
                keep[i] = area in 12..3800 && bw < imgW * 0.28 && bh < imgH * 0.10
            }
            val cleanW = Mat.zeros(imgH, imgW, CvType.CV_8UC1)
            val lRow = IntArray(imgW)
            val outRow = ByteArray(imgW)
            for (y in 0 until imgH) {
                labels.get(y, 0, lRow)
                for (x in 0 until imgW) {
                    val lb = lRow[x]
                    outRow[x] = if (lb > 0 && keep[lb]) 255.toByte() else 0.toByte()
                }
                cleanW.put(y, 0, outRow)
            }

            // Dilate text letters into cohesive speech-bubble clusters
            val mergeK = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(34.0, 24.0))
            val merged = Mat()
            Imgproc.dilate(cleanW, merged, mergeK)
            val contours = ArrayList<MatOfPoint>()
            val hierarchy = Mat()
            Imgproc.findContours(merged, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            for (c in contours) {
                val r = Imgproc.boundingRect(c)
                if (r.width in 60..(imgW * 0.92).toInt() &&
                    r.height in 34..(imgH * 0.42).toInt() &&
                    r.width * r.height >= 3000
                ) {
                    // Verify predominant dark background behind cluster (< 108 mean gray)
                    val sub = gray.submat(r)
                    val meanVal = Core.mean(sub).`val`[0]
                    sub.release()
                    if (meanVal < 108.0) {
                        results.add(padRect(r, imgW, imgH, 16))
                    }
                }
                c.release()
            }
            ch.forEach { it.release() }; m1.release(); whiteness.release(); wBin.release()
            labels.release(); stats.release(); centroids.release()
            cleanW.release(); mergeK.release(); merged.release(); hierarchy.release()
        }

        rgba.release(); bgr.release(); gray.release()
        return mergeOverlappingRects(results)
    }

    /**
     * Builds an in-memory numbered contact sheet Bitmap from detected bubbles on a SINGLE image.
     * Used directly by AiBubbleReader (Gemini Vision) to send all bubbles at full sharp resolution
     * in ONE single API call!
     */
    fun buildInMemorySheet(
        source: Bitmap,
        bubbles: List<DetectedBubble>,
        maxCols: Int = 3
    ): Bitmap? {
        if (bubbles.isEmpty()) return null
        val count = bubbles.size
        val cols = min(maxCols, max(1, count))
        val rows = ceil(count.toFloat() / cols).toInt()
        val cellW = 540
        val cellH = 380
        val headerH = 40
        val gap = 14
        val sheetW = cols * cellW + (cols + 1) * gap
        val sheetH = rows * (cellH + headerH) + (rows + 1) * gap

        val sheet = Bitmap.createBitmap(sheetW, sheetH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sheet)
        canvas.drawColor(Color.rgb(255, 0, 255)) // Pure magenta fiducial grid

        val headerPaint = Paint().apply { color = Color.rgb(18, 20, 24); style = Paint.Style.FILL }
        val cellBgPaint = Paint().apply { color = Color.rgb(30, 32, 36); style = Paint.Style.FILL }
        val numPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 26f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }

        bubbles.forEachIndexed { idx, b ->
            val r = idx / cols
            val c = idx % cols
            val gx = gap + c * (cellW + gap)
            val gy = gap + r * (cellH + headerH + gap)

            canvas.drawRect(gx.toFloat(), gy.toFloat(), (gx + cellW).toFloat(), (gy + headerH).toFloat(), headerPaint)
            canvas.drawText("#${idx + 1}", gx + cellW / 2f, gy + headerH * 0.72f, numPaint)

            val imgTop = gy + headerH
            canvas.drawRect(gx.toFloat(), imgTop.toFloat(), (gx + cellW).toFloat(), (imgTop + cellH).toFloat(), cellBgPaint)

            val pad = 10
            val sx1 = (b.left - pad).coerceIn(0, source.width - 1)
            val sy1 = (b.top - pad).coerceIn(0, source.height - 1)
            val sx2 = (b.right + pad).coerceIn(sx1 + 2, source.width)
            val sy2 = (b.bottom + pad).coerceIn(sy1 + 2, source.height)
            val sw = sx2 - sx1
            val sh = sy2 - sy1
            val scale = min(cellW.toFloat() / sw, cellH.toFloat() / sh)
            val dw = (sw * scale).toInt().coerceAtLeast(1)
            val dh = (sh * scale).toInt().coerceAtLeast(1)
            val dx = gx + (cellW - dw) / 2
            val dy = imgTop + (cellH - dh) / 2

            val srcRect = android.graphics.Rect(sx1, sy1, sx2, sy2)
            val dstRect = android.graphics.Rect(dx, dy, dx + dw, dy + dh)
            canvas.drawBitmap(source, srcRect, dstRect, Paint(Paint.FILTER_BITMAP_FLAG))
        }
        return sheet
    }

    /**
     * Exports a high-res numbered contact sheet for the Gemini App (Nano Banana FREE via Pro plan!),
     * saves the session metadata JSON, copies the precision prompt to clipboard, and opens Share Intent!
     */
    suspend fun exportContactSheetForGeminiApp(
        context: Context,
        items: List<Pair<String, Bitmap>>, // (sourceKey, pageBitmap)
        bubblesByKey: Map<String, List<android.graphics.Rect>>,
        maxBubbles: Int = 9
    ): Pair<ContactSheetSession, Uri>? = withContext(Dispatchers.Default) {
        val rawCrops = mutableListOf<Triple<String, android.graphics.Rect, Bitmap>>()
        for ((key, bmp) in items) {
            val rects = bubblesByKey[key] ?: detectBubbleBoxesOpenCv(bmp)
            for (r in rects) {
                if (rawCrops.size >= maxBubbles) break
                val l = r.left.coerceIn(0, bmp.width - 2)
                val t = r.top.coerceIn(0, bmp.height - 2)
                val ri = r.right.coerceIn(l + 2, bmp.width)
                val bo = r.bottom.coerceIn(t + 2, bmp.height)
                rawCrops.add(Triple(key, android.graphics.Rect(l, t, ri, bo), bmp))
            }
            if (rawCrops.size >= maxBubbles) break
        }
        if (rawCrops.isEmpty()) return@withContext null

        val cols = when {
            rawCrops.size <= 2 -> rawCrops.size
            rawCrops.size <= 6 -> 3
            else -> 3
        }
        val rows = ceil(rawCrops.size.toFloat() / cols).toInt()
        val cellW = 600
        val cellH = 440
        val headerH = 44
        val gap = 16
        val sheetW = cols * cellW + (cols + 1) * gap
        val sheetH = rows * (cellH + headerH) + (rows + 1) * gap

        val sheet = Bitmap.createBitmap(sheetW, sheetH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sheet)
        canvas.drawColor(Color.rgb(255, 0, 255)) // Pure magenta fiducial grid for alignment

        val headerPaint = Paint().apply { color = Color.rgb(16, 18, 22); style = Paint.Style.FILL }
        val cellBgPaint = Paint().apply { color = Color.rgb(24, 26, 30); style = Paint.Style.FILL }
        val numPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 28f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }

        val slots = mutableListOf<SheetBubbleSlot>()
        rawCrops.forEachIndexed { idx, (key, rect, srcBmp) ->
            val r = idx / cols
            val c = idx % cols
            val gx = gap + c * (cellW + gap)
            val gy = gap + r * (cellH + headerH + gap)

            canvas.drawRect(gx.toFloat(), gy.toFloat(), (gx + cellW).toFloat(), (gy + headerH).toFloat(), headerPaint)
            canvas.drawText("#${idx + 1}", gx + cellW / 2f, gy + headerH * 0.72f, numPaint)

            val imgTop = gy + headerH
            canvas.drawRect(gx.toFloat(), imgTop.toFloat(), (gx + cellW).toFloat(), (imgTop + cellH).toFloat(), cellBgPaint)

            val sw = rect.width().coerceAtLeast(1)
            val sh = rect.height().coerceAtLeast(1)
            val scale = min(cellW.toFloat() / sw, cellH.toFloat() / sh)
            val dw = (sw * scale).toInt().coerceAtLeast(1)
            val dh = (sh * scale).toInt().coerceAtLeast(1)
            val dx = gx + (cellW - dw) / 2
            val dy = imgTop + (cellH - dh) / 2

            canvas.drawBitmap(srcBmp, rect, android.graphics.Rect(dx, dy, dx + dw, dy + dh), Paint(Paint.FILTER_BITMAP_FLAG))

            slots.add(
                SheetBubbleSlot(
                    id = idx + 1,
                    sourceKey = key,
                    origLeft = rect.left,
                    origTop = rect.top,
                    origRight = rect.right,
                    origBottom = rect.bottom,
                    cellImgX = dx,
                    cellImgY = dy,
                    cellImgW = dw,
                    cellImgH = dh
                )
            )
        }

        // Save PNG to cache & Gallery (Pictures/SManga/)
        val cacheFile = File(context.cacheDir, "nano_banana_sheet.png")
        FileOutputStream(cacheFile).use { sheet.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val shareUri = saveToGalleryAndGetUri(context, sheet, "SManga_NB_${System.currentTimeMillis()}.png")

        val session = ContactSheetSession(sheetW, sheetH, cols, rows, slots, cacheFile.absolutePath)
        File(context.cacheDir, SESSION_FILE).writeText(gson.toJson(session))
        sheet.recycle()

        if (shareUri != null) session to shareUri else null
    }

    fun buildNanoBananaPrompt(bubbleCount: Int): String = """
        Translate every numbered manga/manhwa speech bubble (#1 to #$bubbleCount) in this grid into natural, fluent, dramatic Arabic.
        STRICT RULES:
        1. KEEP the exact same grid layout, pure magenta (#FF00FF) borders, dark header bars (#1, #2...), cell sizes, and aspect ratios. DO NOT move, resize, or crop any cell.
        2. Inside each cell, COMPLETELY erase the original English/Korean/Japanese text and seamlessly reconstruct the bubble background (including gradients, dark splatter textures, and effects).
        3. Draw the Arabic translation centered cleanly INSIDE each speech bubble with crisp, properly connected RTL Arabic letters.
        4. Match the original text style and color (including multi-color gradient text if the original text has a gradient!).
        5. Leave every character face, artwork, and bubble border completely unchanged.
    """.trimIndent()

    fun shareSheetToGeminiApp(context: Context, imageUri: Uri, bubbleCount: Int) {
        val prompt = buildNanoBananaPrompt(bubbleCount)
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("SManga Nano Banana Prompt", prompt))
        Toast.makeText(context, "تم نسخ أمر الترجمة تلقائياً! الصقه مع الصورة في تطبيق Gemini (Nano Banana)", Toast.LENGTH_LONG).show()

        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, imageUri)
            putExtra(Intent.EXTRA_TEXT, prompt)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            // Prefer Google Gemini app if installed, else show chooser
            `package` = "com.google.android.apps.bard"
        }
        runCatching {
            context.startActivity(intent)
        }.onFailure {
            val fallback = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, imageUri)
                putExtra(Intent.EXTRA_TEXT, prompt)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(fallback, "إرسال الشبكة إلى Gemini (Nano Banana)"))
        }
    }

    fun loadLastSession(context: Context): ContactSheetSession? {
        val f = File(context.cacheDir, SESSION_FILE)
        if (!f.exists()) return null
        return runCatching { gson.fromJson(f.readText(), ContactSheetSession::class.java) }.getOrNull()
    }

    /**
     * Imports a Nano Banana edited contact sheet image, re-aligns to exact saved dimensions,
     * crops each numbered bubble (#1..#N), feathers outer 8px edge for invisible blending,
     * and composites each bubble straight back into its exact original page coordinates!
     */
    suspend fun reapplyReturnedSheet(
        context: Context,
        returnedBitmap: Bitmap,
        session: ContactSheetSession,
        originalBitmaps: Map<String, Bitmap>
    ): Map<String, Bitmap> = withContext(Dispatchers.Default) {
        // Align returned image size exactly to saved contact-sheet dimensions
        val aligned = if (returnedBitmap.width != session.sheetWidth || returnedBitmap.height != session.sheetHeight) {
            Bitmap.createScaledBitmap(returnedBitmap, session.sheetWidth, session.sheetHeight, true)
        } else returnedBitmap

        val updated = mutableMapOf<String, Bitmap>()
        for (slot in session.slots) {
            val origBase = updated[slot.sourceKey] ?: originalBitmaps[slot.sourceKey]?.copy(Bitmap.Config.ARGB_8888, true) ?: continue
            updated[slot.sourceKey] = origBase

            val sx1 = slot.cellImgX.coerceIn(0, aligned.width - 2)
            val sy1 = slot.cellImgY.coerceIn(0, aligned.height - 2)
            val sx2 = (slot.cellImgX + slot.cellImgW).coerceIn(sx1 + 2, aligned.width)
            val sy2 = (slot.cellImgY + slot.cellImgH).coerceIn(sy1 + 2, aligned.height)
            val crop = Bitmap.createBitmap(aligned, sx1, sy1, sx2 - sx1, sy2 - sy1)

            val ow = (slot.origRight - slot.origLeft).coerceAtLeast(1)
            val oh = (slot.origBottom - slot.origTop).coerceAtLeast(1)
            val resized = Bitmap.createScaledBitmap(crop, ow, oh, true)
            crop.recycle()

            // Smooth 8px feathered alpha edge paste so zero rectangular seam is visible!
            pasteWithFeather(origBase, resized, slot.origLeft, slot.origTop, featherPx = 8)
            resized.recycle()
        }
        if (aligned !== returnedBitmap) aligned.recycle()
        updated
    }

    private fun pasteWithFeather(dst: Bitmap, patch: Bitmap, left: Int, top: Int, featherPx: Int) {
        val pw = patch.width
        val ph = patch.height
        val dstPixels = IntArray(pw * ph)
        val patchPixels = IntArray(pw * ph)
        val safeL = left.coerceIn(0, dst.width - 1)
        val safeT = top.coerceIn(0, dst.height - 1)
        val drawW = min(pw, dst.width - safeL)
        val drawH = min(ph, dst.height - safeT)
        if (drawW <= 2 || drawH <= 2) return

        dst.getPixels(dstPixels, 0, drawW, safeL, safeT, drawW, drawH)
        patch.getPixels(patchPixels, 0, drawW, 0, 0, drawW, drawH)

        val f = featherPx.toFloat().coerceAtLeast(1f)
        for (y in 0 until drawH) {
            val dy = min(y, drawH - 1 - y).toFloat()
            val ay = (dy / f).coerceIn(0f, 1f)
            for (x in 0 until drawW) {
                val dx = min(x, drawW - 1 - x).toFloat()
                val ax = (dx / f).coerceIn(0f, 1f)
                val alpha = min(ax, ay)
                val i = y * drawW + x
                val pp = patchPixels[i]
                // Skip accidental pure magenta leak if a border pixel slipped in
                if (Color.red(pp) > 220 && Color.green(pp) < 40 && Color.blue(pp) > 220) continue
                if (alpha >= 0.99f) {
                    dstPixels[i] = pp
                } else {
                    val dp = dstPixels[i]
                    val r = (Color.red(dp) * (1 - alpha) + Color.red(pp) * alpha).toInt()
                    val g = (Color.green(dp) * (1 - alpha) + Color.green(pp) * alpha).toInt()
                    val b = (Color.blue(dp) * (1 - alpha) + Color.blue(pp) * alpha).toInt()
                    dstPixels[i] = Color.rgb(r, g, b)
                }
            }
        }
        dst.setPixels(dstPixels, 0, drawW, safeL, safeT, drawW, drawH)
    }

    private fun saveToGalleryAndGetUri(context: Context, bmp: Bitmap, fileName: String): Uri? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val cv = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/SManga")
                }
                val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
                if (uri != null) {
                    context.contentResolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                }
                uri
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "SManga").apply { mkdirs() }
                val f = File(dir, fileName)
                FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
            }
        }.onFailure {
            Log.e("NanoBananaBridge", "Save to gallery failed: ${it.message}")
        }.getOrNull()
    }

    private fun isCandidateBubbleRect(r: Rect, imgW: Int, imgH: Int): Boolean {
        if (r.width < 68 || r.height < 42) return false
        if (r.width > imgW * 0.92 || r.height > imgH * 0.45) return false
        val area = r.width * r.height
        return area >= 4500
    }

    private fun padRect(r: Rect, imgW: Int, imgH: Int, pad: Int): android.graphics.Rect {
        return android.graphics.Rect(
            (r.x - pad).coerceAtLeast(0),
            (r.y - pad).coerceAtLeast(0),
            (r.x + r.width + pad).coerceAtMost(imgW),
            (r.y + r.height + pad).coerceAtMost(imgH)
        )
    }

    private fun mergeOverlappingRects(rects: List<android.graphics.Rect>): List<android.graphics.Rect> {
        val kept = mutableListOf<android.graphics.Rect>()
        val sorted = rects.sortedByDescending { it.width() * it.height() }
        for (r in sorted) {
            val dup = kept.any { e ->
                val ix = min(r.right, e.right) - max(r.left, e.left)
                val iy = min(r.bottom, e.bottom) - max(r.top, e.top)
                if (ix <= 0 || iy <= 0) false
                else {
                    val inter = ix * iy
                    val minA = min(r.width() * r.height(), e.width() * e.height()).coerceAtLeast(1)
                    inter.toFloat() / minA > 0.42f
                }
            }
            if (!dup) kept.add(r)
        }
        return kept.sortedWith(compareBy({ it.top }, { it.left }))
    }

    companion object {
        private const val SESSION_FILE = "nano_banana_session.json"
    }
}
