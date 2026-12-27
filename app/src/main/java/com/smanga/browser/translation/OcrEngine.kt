package com.smanga.browser.translation

import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Base64
import android.util.Log
import com.google.gson.Gson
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
 * Multi-tier REAL OCR Engine:
 *  - Tier 1: Google ML Kit v2 (Latin, Japanese, Korean, Chinese) — on-device, fast
 *  - Tier 2: OpenCV CLAHE + unsharp mask + overlapping vertical webtoon tiling (for italic/broken/low-contrast text)
 *  - Tier 3: Google Cloud Vision DOCUMENT_TEXT_DETECTION (exact same OCR engine behind Google Translate!)
 *  - Tier 4: Gemini Vision multimodal OCR (when AI keys are configured and quality = High)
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
        val rawLines = mutableListOf<LineBox>()
        val targetScript = resolveScript(settings.sourceLang)

        // Tier 3: Google Cloud Vision DOCUMENT_TEXT_DETECTION (if configured & High Quality)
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
                return@withContext groupLinesIntoBubbles(cloudLines, targetScript, bitmap)
            }
        }

        // Tier 4: Gemini Vision OCR for complex broken/italic fonts when AI key mode & High Quality
        if (settings.ocrQualityLevel == 2 &&
            settings.engineMode == TranslationEngineMode.AI_KEY &&
            aiKeys.any { it.key.isNotBlank() }
        ) {
            val provider = AiProvider.entries.find { it.id == settings.aiProviderId } ?: AiProvider.GEMINI
            if (provider.supportsVision) {
                val visionBubbles = runCatching {
                    runAiVisionOcr(bitmap, settings, aiKeys, provider)
                }.onFailure {
                    Log.w("OcrEngine", "AI Vision OCR failed, falling back to ML Kit: ${it.message}")
                }.getOrNull()
                if (!visionBubbles.isNullOrEmpty()) {
                    return@withContext visionBubbles
                }
            }
        }

        // Tier 1 & 2: Google ML Kit v2 with OpenCV enhancement & overlapping tall-strip tiling
        val tileHeight = when (settings.ocrQualityLevel) {
            0 -> 2600
            1 -> 1800
            else -> 1400
        }
        val overlap = when (settings.ocrQualityLevel) {
            0 -> 180
            1 -> 260
            else -> 320
        }

        val effectiveScript = if (settings.sourceLang == "auto") {
            detectedChapterScript ?: autoDetectBestScript(bitmap).also {
                detectedChapterScript = it
            }
        } else {
            targetScript
        }

        val tiles = buildVerticalTiles(bitmap.height, tileHeight, overlap)
        for ((yStart, yEnd) in tiles) {
            val tileH = yEnd - yStart
            if (tileH < 24) continue
            val tile = Bitmap.createBitmap(bitmap, 0, yStart, bitmap.width, tileH)

            // Pass 1: original tile with active script recognizer
            val mlLines = runMlKitOnBitmap(tile, effectiveScript)
            for (line in mlLines) {
                rawLines.add(offsetLine(line, yStart))
            }

            // Pass 2 (Balanced & High Quality): OpenCV CLAHE + Unsharp Mask for italic/broken/stylized fonts
            if (settings.ocrQualityLevel >= 1 && SMangaApp.instance.openCvReady) {
                val enhanced = enhanceForComplexFonts(tile)
                val enhancedLines = runMlKitOnBitmap(enhanced, effectiveScript)
                for (line in enhancedLines) {
                    val shifted = offsetLine(line, yStart)
                    if (!isDuplicateLine(shifted, rawLines)) {
                        rawLines.add(shifted)
                    }
                }
                enhanced.recycle()
            }

            // Pass 3 (High Quality): inverted pass catches glowing white text on dark/gradient art
            if (settings.ocrQualityLevel == 2 && SMangaApp.instance.openCvReady) {
                val inverted = invertBitmap(tile)
                val invLines = runMlKitOnBitmap(inverted, effectiveScript)
                for (line in invLines) {
                    val shifted = offsetLine(line, yStart)
                    if (!isDuplicateLine(shifted, rawLines)) {
                        rawLines.add(shifted)
                    }
                }
                inverted.recycle()
            }

            if (tile !== bitmap) tile.recycle()
        }

        // Deduplicate across tile overlaps & filter junk noise
        val cleaned = deduplicateLines(rawLines).filter { isValidComicText(it) }
        groupLinesIntoBubbles(cleaned, effectiveScript, bitmap)
    }

    private suspend fun autoDetectBestScript(bitmap: Bitmap): String {
        val sampleH = min(bitmap.height, 2200)
        val sample = if (sampleH < bitmap.height) {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, sampleH)
        } else {
            bitmap
        }
        val candidates = listOf("en", "ko", "ja", "zh")
        var bestScript = "en"
        var bestScore = -1
        for (sc in candidates) {
            val lines = runCatching { runMlKitOnBitmap(sample, sc) }.getOrDefault(emptyList())
            val score = lines.sumOf { line ->
                val txt = line.text.trim()
                val scriptBonus = when (sc) {
                    "ko" -> txt.count { it in '\uAC00'..'\uD7AF' || it in '\u3130'..'\u318F' } * 3
                    "ja" -> txt.count { it in '\u3040'..'\u30FF' || it in '\u4E00'..'\u9FFF' } * 3
                    "zh" -> txt.count { it in '\u4E00'..'\u9FFF' } * 2
                    else -> txt.count { it in 'a'..'z' || it in 'A'..'Z' }
                }
                scriptBonus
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

    /**
     * Exact same engine class behind Google Translate Lens/Camera:
     * Google Cloud Vision DOCUMENT_TEXT_DETECTION — excels on broken, italic, skewed, vertical fonts!
     */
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
        scaled.compress(Bitmap.CompressFormat.JPEG, 90, baos)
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
        val url = "https://vision.googleapis.com/v1/images:annotate?key=${apiKey.trim()}"
        val req = Request.Builder()
            .url(url)
            .post(payload.toRequestBody("application/json".toMediaType()))
            .build()

        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Cloud Vision HTTP ${resp.code}")
            }
            val bodyStr = resp.body?.string() ?: return@withContext emptyList()
            val root = gson.fromJson(bodyStr, JsonObject::class.java)
            val responses = root.getAsJsonArray("responses") ?: return@withContext emptyList()
            if (responses.size() == 0) return@withContext emptyList()
            val fullText = responses[0].asJsonObject.getAsJsonObject("fullTextAnnotation")
                ?: return@withContext emptyList()
            val pages = fullText.getAsJsonArray("pages") ?: return@withContext emptyList()
            val invScale = 1f / scale
            val lines = mutableListOf<LineBox>()

            for (p in pages) {
                val blocks = p.asJsonObject.getAsJsonArray("blocks") ?: continue
                for (b in blocks) {
                    val paragraphs = b.asJsonObject.getAsJsonArray("paragraphs") ?: continue
                    for (para in paragraphs) {
                        val words = para.asJsonObject.getAsJsonArray("words") ?: continue
                        val paraText = StringBuilder()
                        var minX = Int.MAX_VALUE
                        var minY = Int.MAX_VALUE
                        var maxX = Int.MIN_VALUE
                        var maxY = Int.MIN_VALUE
                        for (w in words) {
                            val wObj = w.asJsonObject
                            val symbols = wObj.getAsJsonArray("symbols") ?: continue
                            val wordStr = StringBuilder()
                            for (s in symbols) {
                                wordStr.append(s.asJsonObject.get("text")?.asString ?: "")
                            }
                            if (paraText.isNotEmpty()) paraText.append(" ")
                            paraText.append(wordStr)
                            val verts = wObj.getAsJsonObject("boundingBox")?.getAsJsonArray("vertices")
                                ?: continue
                            for (v in verts) {
                                val vo = v.asJsonObject
                                val x = ((vo.get("x")?.asFloat ?: 0f) * invScale).toInt()
                                val y = ((vo.get("y")?.asFloat ?: 0f) * invScale).toInt()
                                minX = min(minX, x)
                                minY = min(minY, y)
                                maxX = max(maxX, x)
                                maxY = max(maxY, y)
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

    /**
     * AI Vision OCR + direct bubble translation for extreme broken/italic/SFX fonts!
     */
    private suspend fun runAiVisionOcr(
        bitmap: Bitmap,
        settings: TranslationSettings,
        aiKeys: List<AiKeyEntry>,
        provider: AiProvider
    ): List<DetectedBubble> = withContext(Dispatchers.IO) {
        val targetLangName = TranslationEngine.langName(settings.targetLang)
        val prompt = """
            You are an expert manga/manhwa OCR and translator.
            Detect ALL speech bubbles, narration boxes, and dialogue text in this image (including italic, skewed, broken, stylized, vertical, or multi-color gradient bubbles).
            Return ONLY valid JSON array (no markdown fences) where each item is:
            {"box":[ymin,xmin,ymax,xmax],"text":"original text","translated":"natural $targetLangName translation"}
            Use normalized coordinates 0..1000. Ignore watermarks/URLs.
        """.trimIndent()

        val jsonText = translationEngine.callVisionWithKeyRotation(
            bitmap = bitmap,
            prompt = prompt,
            settings = settings,
            keys = aiKeys,
            provider = provider
        ) ?: return@withContext emptyList()

        parseAiVisionBubbles(jsonText, bitmap.width, bitmap.height, settings.sourceLang)
    }

    private fun parseAiVisionBubbles(
        raw: String,
        imgW: Int,
        imgH: Int,
        script: String
    ): List<DetectedBubble> {
        val cleaned = raw
            .replace("```json", "")
            .replace("```", "")
            .trim()
        val start = cleaned.indexOf('[')
        val end = cleaned.lastIndexOf(']')
        if (start == -1 || end <= start) return emptyList()
        val slice = cleaned.substring(start, end + 1)

        return runCatching {
            val arr = gson.fromJson(slice, com.google.gson.JsonArray::class.java)
            val result = mutableListOf<DetectedBubble>()
            for (el in arr) {
                val obj = el.asJsonObject
                val box = obj.getAsJsonArray("box") ?: continue
                if (box.size() < 4) continue
                val top = ((box[0].asFloat / 1000f) * imgH).toInt().coerceIn(0, imgH - 1)
                val left = ((box[1].asFloat / 1000f) * imgW).toInt().coerceIn(0, imgW - 1)
                val bottom = ((box[2].asFloat / 1000f) * imgH).toInt().coerceIn(top + 1, imgH)
                val right = ((box[3].asFloat / 1000f) * imgW).toInt().coerceIn(left + 1, imgW)
                val orig = obj.get("text")?.asString?.trim() ?: ""
                val trans = obj.get("translated")?.asString?.trim() ?: ""
                if (orig.isBlank()) continue
                result.add(
                    DetectedBubble(
                        left = left,
                        top = top,
                        right = right,
                        bottom = bottom,
                        lines = listOf(LineBox(left, top, right, bottom, orig)),
                        originalText = orig,
                        translatedText = trans,
                        scriptCode = script
                    )
                )
            }
            result
        }.getOrDefault(emptyList())
    }

    /**
     * OpenCV CLAHE contrast boost + unsharp mask sharpens broken, italic & glowing fonts
     * so ML Kit catches nearly twice as many stylized manga lines.
     */
    private fun enhanceForComplexFonts(src: Bitmap): Bitmap {
        val mat = Mat()
        Utils.bitmapToMat(src, mat)
        val bgr = Mat()
        Imgproc.cvtColor(mat, bgr, Imgproc.COLOR_RGBA2BGR)
        val lab = Mat()
        Imgproc.cvtColor(bgr, lab, Imgproc.COLOR_BGR2Lab)
        val channels = ArrayList<Mat>(3)
        Core.split(lab, channels)
        val clahe = Imgproc.createCLAHE(2.4, Size(8.0, 8.0))
        clahe.apply(channels[0], channels[0])
        Core.merge(channels, lab)
        Imgproc.cvtColor(lab, bgr, Imgproc.COLOR_Lab2BGR)

        // Unsharp mask for crisp thin/broken strokes
        val blurred = Mat()
        Imgproc.GaussianBlur(bgr, blurred, Size(0.0, 0.0), 1.5)
        Core.addWeighted(bgr, 1.55, blurred, -0.55, 0.0, bgr)

        val outRgba = Mat()
        Imgproc.cvtColor(bgr, outRgba, Imgproc.COLOR_BGR2RGBA)
        val outBmp = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        Utils.matToBitmap(outRgba, outBmp)

        mat.release(); bgr.release(); lab.release(); blurred.release(); outRgba.release()
        channels.forEach { it.release() }
        return outBmp
    }

    private fun invertBitmap(src: Bitmap): Bitmap {
        val mat = Mat()
        Utils.bitmapToMat(src, mat)
        val rgb = Mat()
        Imgproc.cvtColor(mat, rgb, Imgproc.COLOR_RGBA2RGB)
        Core.bitwise_not(rgb, rgb)
        val rgba = Mat()
        Imgproc.cvtColor(rgb, rgba, Imgproc.COLOR_RGB2RGBA)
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

    private fun offsetLine(l: LineBox, dy: Int): LineBox {
        return l.copy(
            top = l.top + dy,
            bottom = l.bottom + dy,
            polygon = l.polygon.map { (x, y) -> Pair(x, y + dy) }
        )
    }

    private fun isDuplicateLine(candidate: LineBox, existing: List<LineBox>): Boolean {
        val cRect = Rect(candidate.left, candidate.top, candidate.right, candidate.bottom)
        val cArea = (cRect.width() * cRect.height()).coerceAtLeast(1)
        for (e in existing) {
            val eRect = Rect(e.left, e.top, e.right, e.bottom)
            if (!Rect.intersects(cRect, eRect)) continue
            val ix = min(cRect.right, eRect.right) - max(cRect.left, eRect.left)
            val iy = min(cRect.bottom, eRect.bottom) - max(cRect.top, eRect.top)
            val inter = (ix * iy).coerceAtLeast(0)
            val eArea = (eRect.width() * eRect.height()).coerceAtLeast(1)
            val iou = inter.toFloat() / min(cArea, eArea).toFloat()
            if (iou > 0.45f) return true
        }
        return false
    }

    private fun deduplicateLines(lines: List<LineBox>): List<LineBox> {
        val sorted = lines.sortedByDescending { it.text.length }
        val kept = mutableListOf<LineBox>()
        for (l in sorted) {
            if (!isDuplicateLine(l, kept)) kept.add(l)
        }
        return kept
    }

    private fun isValidComicText(line: LineBox): Boolean {
        val t = line.text.trim()
        if (t.isEmpty()) return false
        if (t.length == 1 && !t[0].isLetter() && t[0] != '?' && t[0] != '!') return false
        val w = line.right - line.left
        val h = line.bottom - line.top
        if (w < 10 || h < 8) return false
        // Skip tiny watermark URLs / page numbers
        val lower = t.lowercase()
        if (lower.matches(Regex("^\\d{1,3}$")) && h < 22) return false
        if (lower.contains(".com") && lower.contains("read on")) return false
        return true
    }

    /**
     * Groups adjacent OCR lines belonging to the same speech bubble using spatial proximity
     * and horizontal/vertical alignment so multi-line English/Korean/Japanese dialogue translates cohesively.
     */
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

                    // Vertical gap check: lines inside one speech bubble sit within ~1.15 line heights
                    val vGap = max(cand.top - gBottom, gTop - cand.bottom)
                    val hGap = max(cand.left - gRight, gLeft - cand.right)

                    val horizontallyAligned = abs(cCenterX - gCenterX) <= max(gWidth, (cand.right - cand.left).toFloat()) * 0.65f
                    val similarHeight = cH in (avgLineH * 0.45f)..(avgLineH * 2.15f)
                    val closeVertically = vGap <= avgLineH * 1.15f && hGap <= avgLineH * 1.2f

                    if (horizontallyAligned && similarHeight && closeVertically) {
                        group.add(cand)
                        used[j] = true
                        changed = true
                    }
                }
            }

            val orderedLines = group.sortedWith(compareBy({ it.top }, { it.left }))
            val left = orderedLines.minOf { it.left }.coerceIn(0, bitmap.width - 1)
            val top = orderedLines.minOf { it.top }.coerceIn(0, bitmap.height - 1)
            val right = orderedLines.maxOf { it.right }.coerceIn(left + 1, bitmap.width)
            val bottom = orderedLines.maxOf { it.bottom }.coerceIn(top + 1, bitmap.height)
            val text = orderedLines.joinToString(" ") { it.text }.replace(Regex("\\s+"), " ").trim()

            bubbles.add(
                DetectedBubble(
                    left = left,
                    top = top,
                    right = right,
                    bottom = bottom,
                    lines = orderedLines,
                    originalText = text,
                    scriptCode = script
                )
            )
        }
        return bubbles
    }

    private fun resolveScript(sourceLang: String): String {
        return when (sourceLang.lowercase()) {
            "ja", "jp" -> "ja"
            "ko", "kr" -> "ko"
            "zh", "zh-cn", "zh-tw" -> "zh"
            else -> "en"
        }
    }
}
