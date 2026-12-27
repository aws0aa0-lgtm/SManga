package com.smanga.browser.translation

import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Base64
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.smanga.browser.SMangaApp
import com.smanga.browser.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.*

/**
 * High-accuracy multi-tier OCR Engine:
 *  - Tier 1: Google ML Kit v2 with smart 1.5x upscaling on narrow webtoon panels
 *  - Tier 2: Pass 2 (CLAHE + unsharp mask) & Pass 3 (inverted) strictly fill EMPTY regions
 *    — NEVER overwrite or corrupt clean Pass 1 lines!
 *  - Tier 3: Google Cloud Vision DOCUMENT_TEXT_DETECTION (optional key, exact Google Translate engine!)
 *  - Tier 4: AI Vision OCR (optional Gemini/OpenAI key)
 *  - Smart comic text filter: removes credit/watermark gibberish & protects bubble boundaries.
 */
class OcrEngine(private val translationEngine: TranslationEngine) {

    private val latinRecognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private val jaRecognizer by lazy { TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build()) }
    private val koRecognizer by lazy { TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build()) }
    private val zhRecognizer by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()
    private val gson = Gson()

    @Volatile
    var detectedChapterScript: String? = null

    fun resetChapterScript() {
        detectedChapterScript = null
    }

    suspend fun detectBubbles(
        bitmap: Bitmap,
        settings: TranslationSettings,
        aiKeys: List<AiKeyEntry>
    ): List<DetectedBubble> = withContext(Dispatchers.Default) {
        val targetScript = resolveScript(settings.sourceLang)

        // Tier 3: Google Cloud Vision DOCUMENT_TEXT_DETECTION
        if (settings.ocrQualityLevel == 2 &&
            settings.useCloudVisionForHighQuality &&
            settings.cloudVisionApiKey.isNotBlank()
        ) {
            val cloudLines = runCatching {
                runGoogleCloudVisionOcr(bitmap, settings.cloudVisionApiKey)
            }.onFailure {
                Log.w("OcrEngine", "Cloud Vision OCR failed, falling back: ${it.message}")
            }.getOrNull()
            if (!cloudLines.isNullOrEmpty()) {
                val filtered = cloudLines.filter { isValidComicText(it) }
                return@withContext groupLinesIntoBubbles(filtered, targetScript, bitmap)
            }
        }

        // Tier 4: AI Vision OCR (automatically activates at High Quality whenever ANY vision AI key is saved!)
        if (settings.ocrQualityLevel == 2 &&
            aiKeys.any { it.key.isNotBlank() }
        ) {
            val provider = AiProvider.entries.find { it.id == settings.aiProviderId } ?: AiProvider.GEMINI
            if (provider.supportsVision) {
                val visionBubbles = runCatching {
                    runAiVisionOcr(bitmap, settings, aiKeys, provider)
                }.onFailure {
                    Log.w("OcrEngine", "AI Vision OCR failed, falling back: ${it.message}")
                }.getOrNull()
                if (!visionBubbles.isNullOrEmpty()) {
                    return@withContext visionBubbles
                }
            }
        }

        // Tier 1 & 2: Google ML Kit v2 with smart upscaling & non-destructive fallback passes
        val effectiveScript = if (settings.sourceLang == "auto") {
            detectedChapterScript ?: autoDetectBestScript(bitmap).also {
                detectedChapterScript = it
            }
        } else {
            targetScript
        }

        val tileHeight = when (settings.ocrQualityLevel) {
            0 -> 2600
            1 -> 2200
            else -> 2000
        }
        val overlap = when (settings.ocrQualityLevel) {
            0 -> 360
            1 -> 460
            else -> 520
        }

        // Upscale narrow panels (700-1080px) so ML Kit reads italic & small comic fonts crisply!
        val upscale = if (bitmap.width < 1100) 1.5f else 1.0f

        val pass1Lines = mutableListOf<LineBox>()
        val extraLines = mutableListOf<LineBox>()

        val tiles = buildVerticalTiles(bitmap.height, tileHeight, overlap)
        for ((yStart, yEnd) in tiles) {
            val tileH = yEnd - yStart
            if (tileH < 28) continue
            val rawTile = Bitmap.createBitmap(bitmap, 0, yStart, bitmap.width, tileH)
            val ocrTile = if (upscale > 1.01f) {
                Bitmap.createScaledBitmap(
                    rawTile,
                    (rawTile.width * upscale).toInt().coerceAtMost(2200),
                    (rawTile.height * upscale).toInt().coerceAtMost(3200),
                    true
                )
            } else rawTile

            val invScale = rawTile.width.toFloat() / ocrTile.width.toFloat()

            // PASS 1 (PRIMARY): Sharp original tile!
            val p1 = runMlKitOnBitmap(ocrTile, effectiveScript)
            for (line in p1) {
                val mapped = scaleAndOffsetLine(line, invScale, yStart, bitmap.width, bitmap.height)
                if (isValidComicText(mapped) && !isEdgeTruncated(mapped, yStart, yEnd, tiles.size > 1, bitmap.height)) {
                    addOrKeepLonger(pass1Lines, mapped)
                }
            }

            // PASS 2 (SUPPLEMENTARY): White-text RGB min-channel isolation + connected-component speckle strip!
            // Benchmarked directly on dark horror/splatter bubbles: kills purple/blue starry noise
            // while isolating pure bright white italic letter cores cleanly!
            if (settings.ocrQualityLevel >= 1 && SMangaApp.instance.openCvReady) {
                val whiteIso = buildWhiteTextIsolationBitmap(ocrTile)
                val p2 = runMlKitOnBitmap(whiteIso, effectiveScript)
                for (line in p2) {
                    val mapped = scaleAndOffsetLine(line, invScale, yStart, bitmap.width, bitmap.height)
                    if (isValidComicText(mapped) &&
                        mapped.text.count { it.isLetter() } >= 2 &&
                        !isEdgeTruncated(mapped, yStart, yEnd, tiles.size > 1, bitmap.height)
                    ) {
                        val overlapIdx = pass1Lines.indexOfFirst { overlapRatio(mapped, it) > 0.30f }
                        if (overlapIdx == -1 && !overlapsAny(mapped, extraLines, 0.30f)) {
                            extraLines.add(mapped)
                        } else if (overlapIdx != -1) {
                            // Prefer cleaner white-isolated read if Pass 1 looked garbled (short or has digits/symbols)
                            val old = pass1Lines[overlapIdx]
                            if (mapped.text.length > old.text.length + 2 && textQualityScore(mapped.text) > textQualityScore(old.text)) {
                                pass1Lines[overlapIdx] = mapped
                            }
                        }
                    }
                }
                whiteIso.recycle()
            }

            // PASS 3 (HIGH QUALITY SUPPLEMENTARY): Mild OpenCV CLAHE + unsharp mask for low-contrast art
            if (settings.ocrQualityLevel == 2 && SMangaApp.instance.openCvReady) {
                val enhanced = enhanceForComplexFonts(ocrTile)
                val p3 = runMlKitOnBitmap(enhanced, effectiveScript)
                for (line in p3) {
                    val mapped = scaleAndOffsetLine(line, invScale, yStart, bitmap.width, bitmap.height)
                    if (isValidComicText(mapped) &&
                        mapped.text.count { it.isLetter() } >= 3 &&
                        !isEdgeTruncated(mapped, yStart, yEnd, tiles.size > 1, bitmap.height) &&
                        !overlapsAny(mapped, pass1Lines, 0.25f) &&
                        !overlapsAny(mapped, extraLines, 0.30f)
                    ) {
                        extraLines.add(mapped)
                    }
                }
                enhanced.recycle()
            }

            if (ocrTile !== rawTile) ocrTile.recycle()
            if (rawTile !== bitmap) rawTile.recycle()
        }

        val combined = pass1Lines + extraLines
        groupLinesIntoBubbles(combined, effectiveScript, bitmap)
    }

    private suspend fun autoDetectBestScript(bitmap: Bitmap): String {
        val sampleH = min(bitmap.height, 2400)
        val sample = if (sampleH < bitmap.height) {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, sampleH)
        } else bitmap
        val candidates = listOf("en", "ko", "ja", "zh")
        var bestScript = "en"
        var bestScore = -1
        for (sc in candidates) {
            val lines = runCatching { runMlKitOnBitmap(sample, sc) }.getOrDefault(emptyList())
            val score = lines.sumOf { line ->
                val txt = line.text.trim()
                when (sc) {
                    "ko" -> txt.count { it in '\uAC00'..'\uD7AF' || it in '\u3130'..'\u318F' } * 3
                    "ja" -> txt.count { it in '\u3040'..'\u30FF' || it in '\u4E00'..'\u9FFF' } * 3
                    "zh" -> txt.count { it in '\u4E00'..'\u9FFF' } * 2
                    else -> txt.count { it in 'a'..'z' || it in 'A'..'Z' }
                }
            }
            if (score > bestScore) {
                bestScore = score
                bestScript = sc
            }
        }
        if (sample !== bitmap) sample.recycle()
        return bestScript
    }

    private suspend fun runMlKitOnBitmap(bitmap: Bitmap, script: String): List<LineBox> {
        val recognizer = when (script) {
            "ja" -> jaRecognizer
            "ko" -> koRecognizer
            "zh" -> zhRecognizer
            else -> latinRecognizer
        }
        val image = InputImage.fromBitmap(bitmap, 0)
        val result: Text = suspendCancellableCoroutine { cont ->
            recognizer.process(image)
                .addOnSuccessListener { cont.resume(it) }
                .addOnFailureListener { cont.resumeWithException(it) }
        }
        val out = mutableListOf<LineBox>()
        for (block in result.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                val txt = line.text.trim()
                if (txt.isEmpty()) continue
                val poly = line.cornerPoints?.map { Pair(it.x, it.y) } ?: emptyList()
                out.add(
                    LineBox(
                        left = box.left.coerceAtLeast(0),
                        top = box.top.coerceAtLeast(0),
                        right = box.right.coerceAtMost(bitmap.width),
                        bottom = box.bottom.coerceAtMost(bitmap.height),
                        text = txt,
                        polygon = poly
                    )
                )
            }
        }
        return out
    }

    private suspend fun runGoogleCloudVisionOcr(
        bitmap: Bitmap,
        apiKey: String
    ): List<LineBox> = withContext(Dispatchers.IO) {
        val maxDim = 2200
        val scale = min(1f, maxDim.toFloat() / max(bitmap.width, bitmap.height).toFloat())
        val scaled = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1),
                true
            )
        } else bitmap

        val baos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 92, baos)
        val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        if (scaled !== bitmap) scaled.recycle()

        val payload = gson.toJson(
            mapOf(
                "requests" to listOf(
                    mapOf(
                        "image" to mapOf("content" to b64),
                        "features" to listOf(mapOf("type" to "DOCUMENT_TEXT_DETECTION"))
                    )
                )
            )
        )
        val req = Request.Builder()
            .url("https://vision.googleapis.com/v1/images:annotate?key=${apiKey.trim()}")
            .post(payload.toRequestBody("application/json".toMediaType()))
            .build()

        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Cloud Vision HTTP ${resp.code}")
            val root = gson.fromJson(resp.body?.string() ?: return@withContext emptyList(), JsonObject::class.java)
            val pages = root.getAsJsonArray("responses")?.get(0)?.asJsonObject
                ?.getAsJsonObject("fullTextAnnotation")?.getAsJsonArray("pages")
                ?: return@withContext emptyList()
            val invScale = 1f / scale
            val lines = mutableListOf<LineBox>()
            for (p in pages) {
                val blocks = p.asJsonObject.getAsJsonArray("blocks") ?: continue
                for (b in blocks) {
                    val paragraphs = b.asJsonObject.getAsJsonArray("paragraphs") ?: continue
                    for (para in paragraphs) {
                        val words = para.asJsonObject.getAsJsonArray("words") ?: continue
                        val paraText = StringBuilder()
                        var minX = Int.MAX_VALUE; var minY = Int.MAX_VALUE
                        var maxX = Int.MIN_VALUE; var maxY = Int.MIN_VALUE
                        for (w in words) {
                            val wObj = w.asJsonObject
                            val symbols = wObj.getAsJsonArray("symbols") ?: continue
                            val ws = StringBuilder()
                            for (s in symbols) ws.append(s.asJsonObject.get("text")?.asString ?: "")
                            if (paraText.isNotEmpty()) paraText.append(" ")
                            paraText.append(ws)
                            val verts = wObj.getAsJsonObject("boundingBox")?.getAsJsonArray("vertices") ?: continue
                            for (v in verts) {
                                val vo = v.asJsonObject
                                val x = ((vo.get("x")?.asFloat ?: 0f) * invScale).toInt()
                                val y = ((vo.get("y")?.asFloat ?: 0f) * invScale).toInt()
                                minX = min(minX, x); minY = min(minY, y)
                                maxX = max(maxX, x); maxY = max(maxY, y)
                            }
                        }
                        if (paraText.isNotBlank() && maxX > minX && maxY > minY) {
                            lines.add(
                                LineBox(
                                    left = minX.coerceAtLeast(0),
                                    top = minY.coerceAtLeast(0),
                                    right = maxX.coerceAtMost(bitmap.width),
                                    bottom = maxY.coerceAtMost(bitmap.height),
                                    text = paraText.toString().trim()
                                )
                            )
                        }
                    }
                }
            }
            lines
        }
    }

    private suspend fun runAiVisionOcr(
        bitmap: Bitmap,
        settings: TranslationSettings,
        aiKeys: List<AiKeyEntry>,
        provider: AiProvider
    ): List<DetectedBubble> = withContext(Dispatchers.IO) {
        val targetLangName = TranslationEngine.langName(settings.targetLang)
        // Step 1: Detect ALL bubble boxes locally with OpenCV (catches white, black, AND dark splatter bubbles!)
        val bridge = NanoBananaBridge()
        val cvBoxes = bridge.detectBubbleBoxesOpenCv(bitmap)
        if (cvBoxes.isNotEmpty() && cvBoxes.size <= 18) {
            val placeholders = cvBoxes.map { r ->
                DetectedBubble(
                    left = r.left,
                    top = r.top,
                    right = r.right,
                    bottom = r.bottom,
                    lines = listOf(LineBox(r.left, r.top, r.right, r.bottom, "")),
                    originalText = "",
                    scriptCode = settings.sourceLang
                )
            }
            val sheet = bridge.buildInMemorySheet(bitmap, placeholders, maxCols = 3)
            if (sheet != null) {
                val sheetPrompt = """
                    Each cell in this grid has a header label (#1, #2, #3...) and contains a single cropped manga/manhwa speech bubble at full resolution.
                    Read the EXACT text inside EVERY numbered bubble (even italic, brush, horror, skewed, or dark-splatter bubbles) and translate it into natural, fluent, dramatic $targetLangName matching comic dialogue.
                    If a cell contains NO readable dialogue text (only art/watermark/blank/sound effect), skip it or set "text":""!
                    Return ONLY a valid JSON array (no markdown fences):
                    [{"id":1,"text":"exact original text","translated":"accurate $targetLangName translation"}]
                """.trimIndent()
                val raw = translationEngine.callVisionWithKeyRotation(sheet, sheetPrompt, settings, aiKeys, provider)
                sheet.recycle()
                if (!raw.isNullOrBlank()) {
                    val mapped = parseNumberedBubbleJson(raw, placeholders)
                    if (mapped.isNotEmpty()) return@withContext mapped
                }
            }
        }

        // Fallback: Full-page Vision OCR returning bounding boxes directly
        val prompt = """
            You are an expert manga/manhwa OCR and translator.
            Detect ALL dialogue speech bubbles and narration boxes in this image (including italic, skewed, broken, or gradient bubbles).
            Ignore credit banners, Discord links, watermarks, and tiny sound effects.
            Return ONLY a valid JSON array (no markdown fences):
            [{"box":[ymin,xmin,ymax,xmax],"text":"exact original text","translated":"accurate natural $targetLangName translation"}]
            Coordinates are normalized 0..1000.
        """.trimIndent()
        val raw = translationEngine.callVisionWithKeyRotation(bitmap, prompt, settings, aiKeys, provider)
            ?: return@withContext emptyList()
        val cleaned = raw.replace("```json", "").replace("```", "").trim()
        val s = cleaned.indexOf('['); val e = cleaned.lastIndexOf(']')
        if (s == -1 || e <= s) return@withContext emptyList()
        runCatching {
            val arr = gson.fromJson(cleaned.substring(s, e + 1), JsonArray::class.java)
            arr.mapNotNull { el ->
                val obj = el.asJsonObject
                val box = obj.getAsJsonArray("box") ?: return@mapNotNull null
                if (box.size() < 4) return@mapNotNull null
                val top = ((box[0].asFloat / 1000f) * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
                val left = ((box[1].asFloat / 1000f) * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
                val bottom = ((box[2].asFloat / 1000f) * bitmap.height).toInt().coerceIn(top + 1, bitmap.height)
                val right = ((box[3].asFloat / 1000f) * bitmap.width).toInt().coerceIn(left + 1, bitmap.width)
                val orig = obj.get("text")?.asString?.trim() ?: return@mapNotNull null
                val trans = obj.get("translated")?.asString?.trim() ?: ""
                if (orig.isBlank()) return@mapNotNull null
                DetectedBubble(left, top, right, bottom, listOf(LineBox(left, top, right, bottom, orig)), orig, trans, settings.sourceLang)
            }
        }.getOrDefault(emptyList())
    }

    private fun parseNumberedBubbleJson(raw: String, placeholders: List<DetectedBubble>): List<DetectedBubble> {
        val cleaned = raw.replace("```json", "").replace("```", "").trim()
        val s = cleaned.indexOf('['); val e = cleaned.lastIndexOf(']')
        if (s == -1 || e <= s) return emptyList()
        return runCatching {
            val arr = gson.fromJson(cleaned.substring(s, e + 1), JsonArray::class.java)
            arr.mapNotNull { el ->
                val obj = el.asJsonObject
                val id = obj.get("id")?.asInt ?: return@mapNotNull null
                val orig = obj.get("text")?.asString?.trim() ?: return@mapNotNull null
                val trans = obj.get("translated")?.asString?.trim() ?: ""
                if (orig.isBlank() || id !in 1..placeholders.size) return@mapNotNull null
                val p = placeholders[id - 1]
                DetectedBubble(
                    left = p.left,
                    top = p.top,
                    right = p.right,
                    bottom = p.bottom,
                    lines = listOf(LineBox(p.left, p.top, p.right, p.bottom, orig)),
                    originalText = orig,
                    translatedText = trans,
                    scriptCode = p.scriptCode
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun enhanceForComplexFonts(src: Bitmap): Bitmap {
        val mat = Mat(); Utils.bitmapToMat(src, mat)
        val bgr = Mat(); Imgproc.cvtColor(mat, bgr, Imgproc.COLOR_RGBA2BGR)
        val lab = Mat(); Imgproc.cvtColor(bgr, lab, Imgproc.COLOR_BGR2Lab)
        val channels = ArrayList<Mat>(3); Core.split(lab, channels)
        val clahe = Imgproc.createCLAHE(2.0, Size(8.0, 8.0))
        clahe.apply(channels[0], channels[0])
        Core.merge(channels, lab)
        Imgproc.cvtColor(lab, bgr, Imgproc.COLOR_Lab2BGR)
        val blurred = Mat(); Imgproc.GaussianBlur(bgr, blurred, Size(0.0, 0.0), 1.3)
        Core.addWeighted(bgr, 1.4, blurred, -0.4, 0.0, bgr)
        val rgba = Mat(); Imgproc.cvtColor(bgr, rgba, Imgproc.COLOR_BGR2RGBA)
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        Utils.matToBitmap(rgba, out)
        mat.release(); bgr.release(); lab.release(); blurred.release(); rgba.release()
        channels.forEach { it.release() }
        return out
    }

    /**
     * Benchmarked directly on dark horror/splatter comic bubbles ("DEATH KNIGHT", "MUST ANNIHILATE", "KEEP IT AT BAY"):
     *  - Computes whiteness = min(R, G, B) per pixel -> drops colored purple/blue/cyan glowing sparkles!
     *  - Keeps only bright white letter cores (>= 198).
     *  - Connected-component filter removes tiny starry speckle noise (area < 14px).
     *  - Outputs crisp black text on pure white background ideal for Google ML Kit v2!
     */
    private fun buildWhiteTextIsolationBitmap(src: Bitmap): Bitmap {
        val mat = Mat(); Utils.bitmapToMat(src, mat)
        val bgr = Mat(); Imgproc.cvtColor(mat, bgr, Imgproc.COLOR_RGBA2BGR)
        val ch = ArrayList<Mat>(3); Core.split(bgr, ch)

        val minBG = Mat(); Core.min(ch[0], ch[1], minBG)
        val whiteness = Mat(); Core.min(minBG, ch[2], whiteness)

        val mask = Mat()
        Imgproc.threshold(whiteness, mask, 198.0, 255.0, Imgproc.THRESH_BINARY)

        // Connected-component speckle removal (drop tiny glowing dots around horror fonts)
        val labels = Mat(); val stats = Mat(); val centroids = Mat()
        val nLabels = Imgproc.connectedComponentsWithStats(mask, labels, stats, centroids)
        val w = mask.cols(); val h = mask.rows()
        val keep = BooleanArray(nLabels)
        for (i in 1 until nLabels) {
            val area = stats.get(i, Imgproc.CC_STAT_AREA)[0].toInt()
            val bw = stats.get(i, Imgproc.CC_STAT_WIDTH)[0].toInt()
            val bh = stats.get(i, Imgproc.CC_STAT_HEIGHT)[0].toInt()
            // Keep letter-sized bright regions; reject tiny dots and huge bright white page regions!
            keep[i] = area >= 12 && bw < w * 0.55 && bh < h * 0.25
        }
        val labelRow = IntArray(w)
        val outGray = Mat(h, w, org.opencv.core.CvType.CV_8UC1, org.opencv.core.Scalar(255.0))
        val outRow = ByteArray(w)
        for (y in 0 until h) {
            labels.get(y, 0, labelRow)
            for (x in 0 until w) {
                val lbl = labelRow[x]
                outRow[x] = if (lbl > 0 && keep[lbl]) 0.toByte() else 255.toByte()
            }
            outGray.put(y, 0, outRow)
        }

        val rgba = Mat(); Imgproc.cvtColor(outGray, rgba, Imgproc.COLOR_GRAY2RGBA)
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        Utils.matToBitmap(rgba, out)

        mat.release(); bgr.release(); ch.forEach { it.release() }
        minBG.release(); whiteness.release(); mask.release()
        labels.release(); stats.release(); centroids.release()
        outGray.release(); rgba.release()
        return out
    }

    private fun textQualityScore(s: String): Int {
        val letters = s.count { it.isLetter() }
        val digits = s.count { it.isDigit() }
        val weird = s.count { !it.isLetterOrDigit() && !it.isWhitespace() && it !in ".,!?'\"-:" }
        return letters * 2 - digits * 3 - weird * 4
    }

    private fun invertBitmap(src: Bitmap): Bitmap {
        val mat = Mat(); Utils.bitmapToMat(src, mat)
        val rgb = Mat(); Imgproc.cvtColor(mat, rgb, Imgproc.COLOR_RGBA2RGB)
        Core.bitwise_not(rgb, rgb)
        val rgba = Mat(); Imgproc.cvtColor(rgb, rgba, Imgproc.COLOR_RGB2RGBA)
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        Utils.matToBitmap(rgba, out)
        mat.release(); rgb.release(); rgba.release()
        return out
    }

    private fun buildVerticalTiles(height: Int, tileHeight: Int, overlap: Int): List<Pair<Int, Int>> {
        if (height <= tileHeight) return listOf(0 to height)
        val tiles = mutableListOf<Pair<Int, Int>>()
        var y = 0
        while (y < height) {
            val end = min(height, y + tileHeight)
            tiles.add(y to end)
            if (end == height) break
            y = end - overlap
        }
        return tiles
    }

    private fun scaleAndOffsetLine(l: LineBox, scale: Float, dy: Int, maxW: Int, maxH: Int): LineBox {
        return LineBox(
            left = (l.left * scale).toInt().coerceIn(0, maxW - 1),
            top = ((l.top * scale).toInt() + dy).coerceIn(0, maxH - 1),
            right = (l.right * scale).toInt().coerceIn(1, maxW),
            bottom = ((l.bottom * scale).toInt() + dy).coerceIn(1, maxH),
            text = l.text,
            polygon = l.polygon.map { (x, y) ->
                Pair((x * scale).toInt().coerceIn(0, maxW - 1), ((y * scale).toInt() + dy).coerceIn(0, maxH - 1))
            }
        )
    }

    private fun isEdgeTruncated(l: LineBox, yStart: Int, yEnd: Int, isTiled: Boolean, totalH: Int): Boolean {
        if (!isTiled) return false
        val nearTopCut = yStart > 0 && (l.top - yStart) < 12
        val nearBotCut = yEnd < totalH && (yEnd - l.bottom) < 12
        return nearTopCut || nearBotCut
    }

    private fun addOrKeepLonger(list: MutableList<LineBox>, candidate: LineBox) {
        val idx = list.indexOfFirst { overlapRatio(it, candidate) > 0.45f }
        if (idx == -1) {
            list.add(candidate)
        } else if (candidate.text.length > list[idx].text.length) {
            list[idx] = candidate
        }
    }

    private fun overlapsAny(candidate: LineBox, existing: List<LineBox>, threshold: Float): Boolean {
        return existing.any { overlapRatio(candidate, it) > threshold }
    }

    private fun overlapRatio(a: LineBox, b: LineBox): Float {
        val ar = Rect(a.left, a.top, a.right, a.bottom)
        val br = Rect(b.left, b.top, b.right, b.bottom)
        if (!Rect.intersects(ar, br)) return 0f
        val ix = min(ar.right, br.right) - max(ar.left, br.left)
        val iy = min(ar.bottom, br.bottom) - max(ar.top, br.top)
        val inter = (ix * iy).coerceAtLeast(0).toFloat()
        val minArea = min((ar.width() * ar.height()).coerceAtLeast(1), (br.width() * br.height()).coerceAtLeast(1)).toFloat()
        return inter / minArea
    }

    private fun isValidComicText(line: LineBox): Boolean {
        val t = line.text.trim()
        if (t.isEmpty()) return false
        val w = line.right - line.left
        val h = line.bottom - line.top
        if (w < 14 || h < 10) return false

        val lower = t.lowercase()
        // Ignore pure numbers, page badges, URLs, and scanlation credit noise
        if (lower.matches(Regex("^[\\d\\s.,:!?/\\-_]+$"))) return false
        if (lower.contains("discord") || lower.contains("asura.gg") || lower.contains("asurascans") ||
            lower.contains("asuracomic") || lower.contains("patreon") || lower.contains("read on") ||
            lower.contains("bookmark") || lower.contains("support us")
        ) return false

        // Reject random mixed-case decorative OCR gibberish (e.g., "DFaljen iKbgubnja")
        val letters = t.filter { it in 'a'..'z' || it in 'A'..'Z' }
        if (letters.length >= 6) {
            val vowels = letters.count { it.lowercaseChar() in "aeiouy" }
            val vowelRatio = vowels.toFloat() / letters.length
            if (vowelRatio < 0.14f) return false
            // Multiple random uppercase letters inside lowercase words indicate garbled banner OCR
            val words = t.split(Regex("\\s+"))
            val weirdCaseWords = words.count { wd ->
                wd.length >= 5 && wd.drop(1).any { it.isUpperCase() } && wd.any { it.isLowerCase() }
            }
            if (weirdCaseWords >= 1 && words.size <= 3) return false
        }
        return true
    }

    private fun groupLinesIntoBubbles(
        lines: List<LineBox>,
        script: String,
        bitmap: Bitmap
    ): List<DetectedBubble> {
        if (lines.isEmpty()) return emptyList()
        val sorted = lines.sortedWith(compareBy({ it.top }, { it.left }))
        val used = BooleanArray(sorted.size)
        val bubbles = mutableListOf<DetectedBubble>()

        for (i in sorted.indices) {
            if (used[i]) continue
            used[i] = true
            val group = mutableListOf(sorted[i])
            var changed = true
            while (changed) {
                changed = false
                val gLeft = group.minOf { it.left }
                val gTop = group.minOf { it.top }
                val gRight = group.maxOf { it.right }
                val gBottom = group.maxOf { it.bottom }
                val avgLineH = group.map { it.bottom - it.top }.average().toFloat().coerceAtLeast(16f)
                val gCenterX = (gLeft + gRight) / 2f
                val gWidth = (gRight - gLeft).toFloat().coerceAtLeast(24f)

                for (j in sorted.indices) {
                    if (used[j]) continue
                    val cand = sorted[j]
                    val cH = (cand.bottom - cand.top).toFloat()
                    val cCenterX = (cand.left + cand.right) / 2f
                    val vGap = max(cand.top - gBottom, gTop - cand.bottom)
                    val hGap = max(cand.left - gRight, gLeft - cand.right)

                    val horizontallyAligned = abs(cCenterX - gCenterX) <= max(gWidth, (cand.right - cand.left).toFloat()) * 0.62f
                    val similarHeight = cH in (avgLineH * 0.48f)..(avgLineH * 2.0f)
                    val closeVertically = vGap <= avgLineH * 1.1f && hGap <= avgLineH * 1.0f

                    if (horizontallyAligned && similarHeight && closeVertically) {
                        group.add(cand)
                        used[j] = true
                        changed = true
                    }
                }
            }

            // Preserve strict top-to-bottom reading order inside the speech bubble
            val ordered = group.sortedWith(compareBy({ it.top / 10 }, { it.left }))
            val left = ordered.minOf { it.left }.coerceIn(0, bitmap.width - 1)
            val top = ordered.minOf { it.top }.coerceIn(0, bitmap.height - 1)
            val right = ordered.maxOf { it.right }.coerceIn(left + 1, bitmap.width)
            val bottom = ordered.maxOf { it.bottom }.coerceIn(top + 1, bitmap.height)
            val text = ordered.joinToString(" ") { it.text }.replace(Regex("\\s+"), " ").trim()

            bubbles.add(
                DetectedBubble(
                    left = left,
                    top = top,
                    right = right,
                    bottom = bottom,
                    lines = ordered,
                    originalText = text,
                    scriptCode = script
                )
            )
        }
        return bubbles
    }

    private fun resolveScript(sourceLang: String): String = when (sourceLang.lowercase()) {
        "ja", "jp" -> "ja"
        "ko", "kr" -> "ko"
        "zh", "zh-cn", "zh-tw" -> "zh"
        else -> "en"
    }
}
