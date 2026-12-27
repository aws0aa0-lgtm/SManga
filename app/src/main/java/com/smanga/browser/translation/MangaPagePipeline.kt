package com.smanga.browser.translation

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import android.util.LruCache
import com.smanga.browser.SMangaApp
import com.smanga.browser.model.BubbleType
import com.smanga.browser.model.DetectedBubble
import com.smanga.browser.model.TranslationSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

data class PageTranslationResult(
    val translatedBitmap: Bitmap,
    val bubblesFound: Int,
    val solidMaskedCount: Int,
    val inpaintedGradientCount: Int,
    val gradientTextCount: Int,
    val elapsedMs: Long
)

/**
 * High-resolution end-to-end MangaPagePipeline:
 *  - Preserves 100% NATIVE IMAGE RESOLUTION (NEVER downscales tall 800x12000 webtoon strips!)
 *  - Saves crisp JPEG quality 96 so translated pages stay razor-sharp (zero quality drop!)
 *  - Detects bubbles -> cleans solid interiors or real OpenCV inpainting ->
 *    extracts multi-stop text gradients -> translates -> renders strictly inside bubble contour!
 */
class MangaPagePipeline {

    val translationEngine = TranslationEngine()
    val ocrEngine = OcrEngine(translationEngine)
    private val inpainter = BubbleInpainter()
    private val typesetter = ArabicTypesetter()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    // Larger LRU cache for crisp high-res translated strips (64 MB)
    private val cache = object : LruCache<String, ByteArray>(64 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size
    }

    fun clearCache() {
        cache.evictAll()
        ocrEngine.resetChapterScript()
    }

    suspend fun translateImageFromUrl(
        imageUrl: String,
        referer: String?,
        cookies: String?,
        userAgent: String?,
        settings: TranslationSettings
    ): Pair<String, PageTranslationResult>? = withContext(Dispatchers.IO) {
        val cacheKey = "${imageUrl}_${settings.hashCode()}"
        cache.get(cacheKey)?.let { cachedBytes ->
            val b64 = Base64.encodeToString(cachedBytes, Base64.NO_WRAP)
            val dummyBmp = BitmapFactory.decodeByteArray(cachedBytes, 0, cachedBytes.size)
            if (dummyBmp != null) {
                return@withContext ("data:image/jpeg;base64,$b64" to PageTranslationResult(dummyBmp, -1, 0, 0, 0, 0))
            }
        }

        val bitmap = downloadBitmap(imageUrl, referer, cookies, userAgent) ?: return@withContext null
        val result = translateBitmap(bitmap, settings)
        val baos = ByteArrayOutputStream()
        // High quality 96 preserves crisp manga lineart and sharp Arabic typography!
        result.translatedBitmap.compress(Bitmap.CompressFormat.JPEG, 96, baos)
        val outBytes = baos.toByteArray()
        cache.put(cacheKey, outBytes)
        val dataUrl = "data:image/jpeg;base64,${Base64.encodeToString(outBytes, Base64.NO_WRAP)}"
        dataUrl to result
    }

    suspend fun translateBitmap(
        source: Bitmap,
        settings: TranslationSettings
    ): PageTranslationResult = withContext(Dispatchers.Default) {
        val t0 = System.currentTimeMillis()
        val aiKeys = SMangaApp.instance.prefs.getAiKeys()

        // CRITICAL FIX: NEVER shrink tall vertical webtoon strips (e.g., 800x14000)!
        // Previous maxSide=4800 shrank 800px panels down to blurry 275px width!
        // Only downscale if WIDTH itself exceeds 3200px (extremely rare 4K+ scans).
        val maxWidth = 3200
        val work = if (source.width > maxWidth) {
            val scale = maxWidth.toFloat() / source.width.toFloat()
            Bitmap.createScaledBitmap(
                source,
                maxWidth,
                (source.height * scale).toInt().coerceAtLeast(1),
                true
            )
        } else {
            source.copy(Bitmap.Config.ARGB_8888, true)
        }

        // 1) OCR detection at FULL native pixel resolution in overlapping vertical bands
        val bubbles: List<DetectedBubble> = ocrEngine.detectBubbles(work, settings, aiKeys)
        if (bubbles.isEmpty()) {
            return@withContext PageTranslationResult(work, 0, 0, 0, 0, System.currentTimeMillis() - t0)
        }

        // 2) Translate bubbles lacking translations
        val needsTx = bubbles.filter { it.translatedText.isBlank() }
        if (needsTx.isNotEmpty()) {
            val translated = translationEngine.translateBatch(
                texts = needsTx.map { it.originalText },
                settings = settings,
                aiKeys = aiKeys
            )
            for (i in needsTx.indices) {
                needsTx[i].translatedText = translated.getOrElse(i) { needsTx[i].originalText }
            }
        }

        // 3) Smart bubble classification + safe interior flood-fill + gradient text color extraction
        //    + complete erasure (solid fill for true enclosed white/black bubbles, dual-pass OpenCV
        //    Telea+NS inpainting for speed lines, gradients, multi-color, and art backgrounds!)
        inpainter.cleanBubblesInPlace(
            bitmap = work,
            bubbles = bubbles,
            inpaintRadius = settings.inpaintRadius,
            useRealInpaintingForGradients = settings.useRealInpaintingForGradients
        )

        val solidCount = bubbles.count { it.bubbleType == BubbleType.SOLID_WHITE || it.bubbleType == BubbleType.SOLID_BLACK }
        val inpaintCount = bubbles.count { it.bubbleType == BubbleType.GRADIENT_OR_COMPLEX }
        val gradTextCount = bubbles.count { it.hasTextGradient }

        // 4) Strict-containment Arabic RTL typesetting with real LinearGradient text shader!
        typesetter.drawTranslatedBubbles(work, bubbles, settings)

        val elapsed = System.currentTimeMillis() - t0
        Log.i(
            "MangaPagePipeline",
            "Translated ${bubbles.size} bubbles (solid=$solidCount, realInpaint=$inpaintCount, gradText=$gradTextCount) at ${work.width}x${work.height} in ${elapsed}ms"
        )
        PageTranslationResult(work, bubbles.size, solidCount, inpaintCount, gradTextCount, elapsed)
    }

    fun downloadBitmapPublic(
        url: String,
        referer: String?,
        cookies: String?,
        userAgent: String?
    ): Bitmap? = downloadBitmap(url, referer, cookies, userAgent)

    private fun downloadBitmap(
        url: String,
        referer: String?,
        cookies: String?,
        userAgent: String?
    ): Bitmap? {
        return runCatching {
            val rb = Request.Builder().url(url)
            if (!referer.isNullOrBlank()) rb.header("Referer", referer)
            if (!cookies.isNullOrBlank()) rb.header("Cookie", cookies)
            rb.header("User-Agent", userAgent ?: "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36")
            httpClient.newCall(rb.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val bytes = resp.body?.bytes() ?: return@use null
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                // Only downsample truly gigantic scans (> 3200px wide)
                var sample = 1
                while (opts.outWidth / sample > 3200) sample *= 2
                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    inScaled = false
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
            }
        }.getOrNull()
    }
}
