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
import kotlin.math.min

data class PageTranslationResult(
    val translatedBitmap: Bitmap,
    val bubblesFound: Int,
    val solidMaskedCount: Int,
    val inpaintedGradientCount: Int,
    val elapsedMs: Long
)

/**
 * End-to-end REAL manga chapter page translation orchestrator:
 *   Download (with WebView cookies & Referer) -> OCR -> Smart Bubble Classification ->
 *   Solid Mask (B/W) OR Real OpenCV Telea/NS Inpainting (Multi-color/Gradient) ->
 *   Batch Translation (Online / On-Device ML Kit / 10-Key AI Rotation) ->
 *   Native Arabic RTL Typesetting -> LRU Cache!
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

    // In-memory LRU cache keyed by url + settings hash
    private val cache = object : LruCache<String, ByteArray>(36 * 1024 * 1024) {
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
                return@withContext ("data:image/jpeg;base64,$b64" to PageTranslationResult(dummyBmp, -1, 0, 0, 0))
            }
        }

        val bitmap = downloadBitmap(imageUrl, referer, cookies, userAgent) ?: return@withContext null
        val result = translateBitmap(bitmap, settings)
        val baos = ByteArrayOutputStream()
        result.translatedBitmap.compress(Bitmap.CompressFormat.JPEG, 89, baos)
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

        // Guard extreme webtoon heights so bitmap allocation stays fast & OOM-safe
        val maxSide = 4800
        val scale = if (source.height > maxSide) maxSide.toFloat() / source.height.toFloat() else 1f
        val work = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                source,
                (source.width * scale).toInt().coerceAtLeast(1),
                (source.height * scale).toInt().coerceAtLeast(1),
                true
            )
        } else {
            source.copy(Bitmap.Config.ARGB_8888, true)
        }

        // 1) REAL OCR detection (ML Kit v2 / OpenCV CLAHE / Cloud Vision / AI Vision)
        val bubbles: List<DetectedBubble> = ocrEngine.detectBubbles(work, settings, aiKeys)
        if (bubbles.isEmpty()) {
            return@withContext PageTranslationResult(work, 0, 0, 0, System.currentTimeMillis() - t0)
        }

        // 2) Translate bubbles lacking translations (Vision OCR may already provide them)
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

        // 3) REAL text deletion & bubble reconstruction!
        //    Solid white/black bubbles -> crisp solid fill mask.
        //    Multi-color/gradient/complex bubbles -> dual-pass OpenCV Telea + Navier-Stokes inpainting!
        inpainter.cleanBubblesInPlace(
            bitmap = work,
            bubbles = bubbles,
            inpaintRadius = settings.inpaintRadius,
            useRealInpaintingForGradients = settings.useRealInpaintingForGradients
        )

        val solidCount = bubbles.count { it.bubbleType == BubbleType.SOLID_WHITE || it.bubbleType == BubbleType.SOLID_BLACK }
        val inpaintCount = bubbles.count { it.bubbleType == BubbleType.GRADIENT_OR_COMPLEX }

        // 4) Native Arabic RTL typesetting with auto-fit & original color match
        typesetter.drawTranslatedBubbles(work, bubbles, settings)

        val elapsed = System.currentTimeMillis() - t0
        Log.i(
            "MangaPagePipeline",
            "Translated ${bubbles.size} bubbles (solid=$solidCount, realInpaint=$inpaintCount) in ${elapsed}ms"
        )
        PageTranslationResult(work, bubbles.size, solidCount, inpaintCount, elapsed)
    }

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
                // Decode at safe dimensions (downscale only if huge > 2600px wide)
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                var sample = 1
                while (opts.outWidth / sample > 2200) sample *= 2
                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
            }
        }.getOrNull()
    }
}
