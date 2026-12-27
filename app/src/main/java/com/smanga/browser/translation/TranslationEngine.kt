package com.smanga.browser.translation

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.smanga.browser.SMangaApp
import com.smanga.browser.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min

/**
 * REAL Multi-Mode Translation Engine supporting:
 *  1) Online: Google Translate gtx endpoint (fast batching + context separator) with MyMemory fallback
 *  2) On-Device: Google ML Kit Neural Translation (real downloadable offline models!)
 *  3) AI API Key Pool: Up to 10 rotating API keys (Gemini, OpenAI, OpenRouter, Groq, DeepSeek, Custom)
 *     with automatic round-robin + failover on 429/quota/auth errors!
 */
class TranslationEngine {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(18, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()
    private val gson = Gson()
    private var keyCursor = 0
    private val cachedTranslators = mutableMapOf<String, Translator>()

    suspend fun translateBatch(
        texts: List<String>,
        settings: TranslationSettings,
        aiKeys: MutableList<AiKeyEntry>
    ): List<String> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList()
        when (settings.engineMode) {
            TranslationEngineMode.AI_KEY -> {
                val activeKeys = aiKeys.filter { it.key.isNotBlank() }
                if (activeKeys.isNotEmpty()) {
                    val aiResult = runCatching {
                        translateWithAiKeyRotation(texts, settings, aiKeys)
                    }.onFailure {
                        Log.w("TranslationEngine", "AI translation failed, falling back to Online: ${it.message}")
                    }.getOrNull()
                    if (aiResult != null && aiResult.size == texts.size) return@withContext aiResult
                }
                translateOnlineGoogle(texts, settings.sourceLang, settings.targetLang)
            }
            TranslationEngineMode.ON_DEVICE -> {
                val mlResult = runCatching {
                    translateOnDeviceMlKit(texts, settings.sourceLang, settings.targetLang)
                }.onFailure {
                    Log.w("TranslationEngine", "ML Kit offline translate failed, falling back to Online: ${it.message}")
                }.getOrNull()
                if (mlResult != null && mlResult.size == texts.size) mlResult
                else translateOnlineGoogle(texts, settings.sourceLang, settings.targetLang)
            }
            TranslationEngineMode.ONLINE -> {
                translateOnlineGoogle(texts, settings.sourceLang, settings.targetLang)
            }
        }
    }

    /** Real Google Translate gtx API with sentence-case normalization & collision-free batching */
    private suspend fun translateOnlineGoogle(
        texts: List<String>,
        sourceLang: String,
        targetLang: String
    ): List<String> = withContext(Dispatchers.IO) {
        val sl = if (sourceLang.isBlank()) "auto" else sourceLang
        val tl = if (targetLang.isBlank()) "ar" else targetLang
        val normalized = texts.map { normalizeComicCase(repairOcrSlips(it)) }

        if (normalized.size == 1) {
            return@withContext listOf(
                runCatching { callGoogleGtx(normalized[0], sl, tl) }.getOrElse {
                    runCatching { callMyMemory(normalized[0], sl, tl) }.getOrDefault(texts[0])
                }
            )
        }

        // Fast batch call using delimiter Google Translate never swallows
        val sep = "\n\n[[[SM]]]\n\n"
        val joined = normalized.joinToString(sep)
        val batched = runCatching { callGoogleGtx(joined, sl, tl) }.getOrNull()
        if (batched != null) {
            val parts = batched.split(Regex("\\s*\\[\\[\\[SM\\]\\]\\]\\s*")).map { it.trim() }
            if (parts.size == normalized.size && parts.all { it.isNotEmpty() }) {
                return@withContext parts
            }
        }

        // Guaranteed per-bubble alignment fallback
        normalized.mapIndexed { idx, txt ->
            runCatching { callGoogleGtx(txt, sl, tl) }.getOrElse {
                runCatching { callMyMemory(txt, sl, tl) }.getOrDefault(texts[idx])
            }
        }
    }

    private fun repairOcrSlips(input: String): String {
        var s = input.trim()
            .replace('’', '\'')
            .replace('‘', '\'')
            .replace('“', '"')
            .replace('”', '"')
            .replace(Regex("\\s+"), " ")
        // Common ML Kit comic font slips inside English words
        s = s.replace(Regex("\\bs0\\b", RegexOption.IGNORE_CASE), "so")
        s = s.replace(Regex("\\bt0\\b", RegexOption.IGNORE_CASE), "to")
        s = s.replace(Regex("\\bd0\\b", RegexOption.IGNORE_CASE), "do")
        s = s.replace(Regex("\\bn0\\b", RegexOption.IGNORE_CASE), "no")
        s = s.replace(Regex("\\b0f\\b", RegexOption.IGNORE_CASE), "of")
        s = s.replace(Regex("\\b([A-Za-z]+)0([A-Za-z]+)\\b"), "$1o$2")
        s = s.replace(Regex("\\b([A-Za-z]+)1([A-Za-z]+)\\b"), "$1i$2")
        s = s.replace(Regex("\\bcoulp\\b", RegexOption.IGNORE_CASE), "could")
        s = s.replace(Regex("\\bcoulr\\b", RegexOption.IGNORE_CASE), "could")
        s = s.replace(Regex("\\bive\\b", RegexOption.IGNORE_CASE), "live")
        s = s.replace(Regex("\\bforeve\\b", RegexOption.IGNORE_CASE), "forever")
        s = s.replace(Regex("\\bsoi\\b", RegexOption.IGNORE_CASE), "so I")
        s = s.replace(Regex("\\binits\\b", RegexOption.IGNORE_CASE), "in its")
        s = s.replace(Regex("\\bkeepitatby\\b", RegexOption.IGNORE_CASE), "keep it at bay")
        s = s.replace(Regex("\\bkeepitatbay\\b", RegexOption.IGNORE_CASE), "keep it at bay")
        s = s.replace(Regex("\\bput[vy]\\b", RegexOption.IGNORE_CASE), "duty")
        s = s.replace(Regex("\\bbecan[ií]sf\\b", RegexOption.IGNORE_CASE), "because")
        s = s.replace(Regex("\\bbechuse\\b", RegexOption.IGNORE_CASE), "because")
        s = s.replace(Regex("\\bhap\\b", RegexOption.IGNORE_CASE), "had")
        s = s.replace(Regex("\\bpeath\\b", RegexOption.IGNORE_CASE), "death")
        s = s.replace(Regex("\\bdeathknight\\b", RegexOption.IGNORE_CASE), "death knight")
        s = s.replace(Regex("(?<=[A-Za-z\\?])\\s+19\\s+(?=[A-Za-z])"), " in ")
        s = s.replace("|", "I")
        return s
    }

    /**
     * Converts ALL-CAPS comic English ("STOP RESISTING. IT'S POINTLESS.") into natural sentence case
     * so Google Translate stops dropping words like "NEVER" or turning words into acronyms like "IRS".
     * Does NOT capitalize after ellipsis ("...") so phrases like "I couldn't... kill it." translate accurately!
     */
    private fun normalizeComicCase(input: String): String {
        val t = input.trim()
        val letters = t.filter { it.isLetter() && it in 'A'..'z' }
        if (letters.length < 4) return t
        val upperRatio = letters.count { it.isUpperCase() }.toFloat() / letters.length
        if (upperRatio < 0.78f) return t

        val lower = t.lowercase()
        val sb = StringBuilder(lower.length)
        var capNext = true
        for (i in lower.indices) {
            val ch = lower[i]
            if (capNext && ch.isLetter()) {
                sb.append(ch.uppercaseChar())
                capNext = false
            } else {
                sb.append(ch)
            }
            if (ch == '!' || ch == '?' || ch == '\n') {
                capNext = true
            } else if (ch == '.') {
                val isEllipsis = (i > 0 && lower[i - 1] == '.') || (i + 1 < lower.length && lower[i + 1] == '.')
                if (!isEllipsis) capNext = true
            }
        }
        return sb.toString().replace(Regex("\\bi(?=\\s|'|\\.|,|!|\\?|$)"), "I")
    }

    private fun callGoogleGtx(text: String, sl: String, tl: String): String {
        val q = URLEncoder.encode(text, "UTF-8")
        val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=$sl&tl=$tl&dt=t&q=$q"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0")
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Google GTX HTTP ${resp.code}")
            val body = resp.body?.string() ?: return text
            val arr = gson.fromJson(body, JsonArray::class.java)
            val segs = arr[0].asJsonArray
            val sb = StringBuilder()
            for (s in segs) {
                val segArr = s.asJsonArray
                if (segArr.size() > 0 && !segArr[0].isJsonNull) {
                    sb.append(segArr[0].asString)
                }
            }
            return sb.toString().trim().ifEmpty { text }
        }
    }

    private fun callMyMemory(text: String, sl: String, tl: String): String {
        val pair = "${if (sl == "auto") "en" else sl}|$tl"
        val q = URLEncoder.encode(text, "UTF-8")
        val url = "https://api.mymemory.translated.net/get?q=$q&langpair=$pair"
        val req = Request.Builder().url(url).build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("MyMemory HTTP ${resp.code}")
            val root = gson.fromJson(resp.body?.string() ?: return text, JsonObject::class.java)
            return root.getAsJsonObject("responseData")
                ?.get("translatedText")?.asString?.trim()?.ifEmpty { text } ?: text
        }
    }

    /** Real Google ML Kit On-Device Neural Translation (downloads model once if missing) */
    private suspend fun translateOnDeviceMlKit(
        texts: List<String>,
        sourceLang: String,
        targetLang: String
    ): List<String> {
        val srcCode = mapToMlKitLang(if (sourceLang == "auto") "en" else sourceLang)
        val dstCode = mapToMlKitLang(targetLang)
        val key = "$srcCode->$dstCode"
        val translator = synchronized(cachedTranslators) {
            cachedTranslators.getOrPut(key) {
                val opts = TranslatorOptions.Builder()
                    .setSourceLanguage(srcCode)
                    .setTargetLanguage(dstCode)
                    .build()
                Translation.getClient(opts)
            }
        }
        val cond = DownloadConditions.Builder().build()
        suspendCancellableCoroutine<Unit> { cont ->
            translator.downloadModelIfNeeded(cond)
                .addOnSuccessListener { cont.resume(Unit) }
                .addOnFailureListener { cont.resumeWithException(it) }
        }
        return texts.map { txt ->
            suspendCancellableCoroutine { cont ->
                translator.translate(txt)
                    .addOnSuccessListener { cont.resume(it) }
                    .addOnFailureListener { cont.resume(txt) }
            }
        }
    }

    /**
     * Rotates through up to 10 user API keys in order.
     * On quota/429/rate-limit error, temporarily marks that key exhausted (10 min cooldown)
     * and immediately tries the next key without interrupting translation!
     */
    private suspend fun translateWithAiKeyRotation(
        texts: List<String>,
        settings: TranslationSettings,
        allKeys: MutableList<AiKeyEntry>
    ): List<String>? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val provider = AiProvider.entries.find { it.id == settings.aiProviderId } ?: AiProvider.GEMINI
        val eligible = allKeys.filter {
            it.key.isNotBlank() && (it.providerId == provider.id || it.providerId.isBlank())
        }.ifEmpty { allKeys.filter { it.key.isNotBlank() } }

        if (eligible.isEmpty()) return@withContext null

        val ordered = mutableListOf<AiKeyEntry>()
        val active = eligible.filter { it.exhaustedUntil <= now }
        val cooling = eligible.filter { it.exhaustedUntil > now }
        if (active.isNotEmpty()) {
            val start = keyCursor % active.size
            for (i in active.indices) ordered.add(active[(start + i) % active.size])
        }
        ordered.addAll(cooling)

        val targetName = langName(settings.targetLang)
        val numbered = texts.mapIndexed { idx, s -> "${idx + 1}. $s" }.joinToString("\n")
        val prompt = """
            Translate these manga/manhwa speech bubbles into natural, fluent, dramatic $targetName matching comic dialogue tone.
            Keep names and context consistent across lines.
            Return ONLY a valid JSON array of strings with EXACTLY ${texts.size} items in the same order. No explanations.
            Lines:
            $numbered
        """.trimIndent()

        for (entry in ordered) {
            try {
                val entryProvider = AiProvider.entries.find { it.id == entry.providerId } ?: provider
                val raw = if (entryProvider == AiProvider.GEMINI) {
                    callGeminiText(entry.key.trim(), settings.aiModelOverride.ifBlank { entryProvider.defaultModel }, prompt)
                } else {
                    val baseUrl = if (entryProvider == AiProvider.CUSTOM && settings.customBaseUrl.isNotBlank()) {
                        settings.customBaseUrl.trim()
                    } else entryProvider.baseUrl
                    callOpenAiCompatibleText(
                        baseUrl = baseUrl,
                        apiKey = entry.key.trim(),
                        model = settings.aiModelOverride.ifBlank { entryProvider.defaultModel },
                        prompt = prompt
                    )
                }
                val parsed = parseJsonStringArray(raw, texts.size)
                if (parsed != null) {
                    entry.successCount += 1
                    entry.exhaustedUntil = 0L
                    keyCursor = (keyCursor + 1) % max(1, eligible.size)
                    SMangaApp.instance.prefs.saveAiKeys(allKeys)
                    return@withContext parsed
                }
            } catch (e: HttpQuotaException) {
                Log.w("TranslationEngine", "Key '${entry.label}' quota hit (${e.code}), rotating to next key")
                entry.exhaustedUntil = now + 10 * 60 * 1000L
                entry.failCount += 1
                SMangaApp.instance.prefs.saveAiKeys(allKeys)
            } catch (e: Exception) {
                Log.w("TranslationEngine", "Key '${entry.label}' error: ${e.message}")
                entry.failCount += 1
                SMangaApp.instance.prefs.saveAiKeys(allKeys)
            }
        }
        null
    }

    /** Calls Vision-capable AI model with automatic 10-key failover */
    suspend fun callVisionWithKeyRotation(
        bitmap: Bitmap,
        prompt: String,
        settings: TranslationSettings,
        keys: List<AiKeyEntry>,
        provider: AiProvider
    ): String? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val eligible = keys.filter {
            it.key.isNotBlank() && it.exhaustedUntil <= now &&
                (it.providerId == provider.id || provider == AiProvider.GEMINI)
        }.ifEmpty { keys.filter { it.key.isNotBlank() } }
        if (eligible.isEmpty()) return@withContext null

        val maxDim = 1800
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
        scaled.compress(Bitmap.CompressFormat.JPEG, 86, baos)
        val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        if (scaled !== bitmap) scaled.recycle()

        val model = settings.aiModelOverride.ifBlank { provider.defaultModel }
        for (entry in eligible) {
            try {
                val res = if (provider == AiProvider.GEMINI) {
                    callGeminiVision(entry.key.trim(), model, prompt, b64)
                } else {
                    val base = if (provider == AiProvider.CUSTOM && settings.customBaseUrl.isNotBlank()) {
                        settings.customBaseUrl.trim()
                    } else provider.baseUrl
                    callOpenAiVision(base, entry.key.trim(), model, prompt, b64)
                }
                if (!res.isNullOrBlank()) return@withContext res
            } catch (e: HttpQuotaException) {
                entry.exhaustedUntil = now + 10 * 60 * 1000L
                entry.failCount += 1
            } catch (e: Exception) {
                Log.w("TranslationEngine", "Vision call failed on ${entry.label}: ${e.message}")
            }
        }
        null
    }

    private fun callGeminiText(apiKey: String, model: String, prompt: String): String {
        val candidates = listOf(model, "gemini-2.5-flash", "gemini-2.0-flash", "gemini-1.5-flash").distinct()
        val body = gson.toJson(
            mapOf(
                "contents" to listOf(mapOf("parts" to listOf(mapOf("text" to prompt)))),
                "generationConfig" to mapOf("temperature" to 0.25)
            )
        )
        var lastErr: Exception? = null
        for (m in candidates) {
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$m:generateContent"
            val req = Request.Builder()
                .url(url)
                .header("x-goog-api-key", apiKey)
                .header("Content-Type", "application/json")
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.code == 429 || resp.code == 403) throw HttpQuotaException(resp.code)
                if (resp.code == 404) {
                    lastErr = IllegalStateException("Model $m not found (404)")
                    return@use
                }
                if (!resp.isSuccessful) throw IllegalStateException("Gemini HTTP ${resp.code}: ${resp.body?.string()?.take(180)}")
                val root = gson.fromJson(resp.body?.string() ?: "", JsonObject::class.java)
                return root.getAsJsonArray("candidates")
                    ?.get(0)?.asJsonObject
                    ?.getAsJsonObject("content")
                    ?.getAsJsonArray("parts")
                    ?.get(0)?.asJsonObject
                    ?.get("text")?.asString?.trim() ?: ""
            }
        }
        throw lastErr ?: IllegalStateException("Gemini call failed")
    }

    private fun callGeminiVision(apiKey: String, model: String, prompt: String, base64Jpeg: String): String? {
        val candidates = listOf(model, "gemini-2.5-flash", "gemini-2.0-flash", "gemini-1.5-flash").distinct()
        val body = gson.toJson(
            mapOf(
                "contents" to listOf(
                    mapOf(
                        "parts" to listOf(
                            mapOf("text" to prompt),
                            mapOf("inline_data" to mapOf("mime_type" to "image/jpeg", "data" to base64Jpeg))
                        )
                    )
                ),
                "generationConfig" to mapOf("temperature" to 0.1)
            )
        )
        for (m in candidates) {
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$m:generateContent"
            val req = Request.Builder()
                .url(url)
                .header("x-goog-api-key", apiKey)
                .header("Content-Type", "application/json")
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.code == 429 || resp.code == 403) throw HttpQuotaException(resp.code)
                if (resp.code == 404) return@use
                if (!resp.isSuccessful) throw IllegalStateException("Gemini Vision HTTP ${resp.code}: ${resp.body?.string()?.take(180)}")
                val root = gson.fromJson(resp.body?.string() ?: "", JsonObject::class.java)
                return root.getAsJsonArray("candidates")
                    ?.get(0)?.asJsonObject
                    ?.getAsJsonObject("content")
                    ?.getAsJsonArray("parts")
                    ?.get(0)?.asJsonObject
                    ?.get("text")?.asString?.trim()
            }
        }
        return null
    }

    /** Quick 1-tap key verification supporting both AQ. Auth keys and AIza keys */
    suspend fun testGeminiKey(apiKey: String, modelOverride: String = ""): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val m = modelOverride.ifBlank { AiProvider.GEMINI.defaultModel }
            val reply = callGeminiText(apiKey.trim(), m, "Reply with exactly: OK")
            "المفتاح يعمل بنجاح! ($reply)"
        }
    }

    private fun callOpenAiCompatibleText(baseUrl: String, apiKey: String, model: String, prompt: String): String {
        val body = gson.toJson(
            mapOf(
                "model" to model,
                "temperature" to 0.25,
                "messages" to listOf(mapOf("role" to "user", "content" to prompt))
            )
        )
        val req = Request.Builder()
            .url(baseUrl)
            .header("Authorization", "Bearer $apiKey")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (resp.code == 429 || resp.code == 401 || resp.code == 402) throw HttpQuotaException(resp.code)
            if (!resp.isSuccessful) throw IllegalStateException("AI HTTP ${resp.code}")
            val root = gson.fromJson(resp.body?.string() ?: "", JsonObject::class.java)
            return root.getAsJsonArray("choices")
                ?.get(0)?.asJsonObject
                ?.getAsJsonObject("message")
                ?.get("content")?.asString?.trim() ?: ""
        }
    }

    private fun callOpenAiVision(
        baseUrl: String,
        apiKey: String,
        model: String,
        prompt: String,
        base64Jpeg: String
    ): String? {
        val body = gson.toJson(
            mapOf(
                "model" to model,
                "temperature" to 0.1,
                "messages" to listOf(
                    mapOf(
                        "role" to "user",
                        "content" to listOf(
                            mapOf("type" to "text", "text" to prompt),
                            mapOf("type" to "image_url", "image_url" to mapOf("url" to "data:image/jpeg;base64,$base64Jpeg"))
                        )
                    )
                )
            )
        )
        val req = Request.Builder()
            .url(baseUrl)
            .header("Authorization", "Bearer $apiKey")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (resp.code == 429 || resp.code == 401 || resp.code == 402) throw HttpQuotaException(resp.code)
            if (!resp.isSuccessful) throw IllegalStateException("AI Vision HTTP ${resp.code}")
            val root = gson.fromJson(resp.body?.string() ?: "", JsonObject::class.java)
            return root.getAsJsonArray("choices")
                ?.get(0)?.asJsonObject
                ?.getAsJsonObject("message")
                ?.get("content")?.asString?.trim()
        }
    }

    private fun parseJsonStringArray(raw: String, expectedSize: Int): List<String>? {
        val clean = raw.replace("```json", "").replace("```", "").trim()
        val s = clean.indexOf('[')
        val e = clean.lastIndexOf(']')
        if (s == -1 || e <= s) return null
        return runCatching {
            val arr = gson.fromJson(clean.substring(s, e + 1), JsonArray::class.java)
            val list = arr.map { it.asString.trim() }
            if (list.size == expectedSize) list else null
        }.getOrNull()
    }

    private fun mapToMlKitLang(code: String): String {
        return when (code.lowercase()) {
            "ar" -> TranslateLanguage.ARABIC
            "ja" -> TranslateLanguage.JAPANESE
            "ko" -> TranslateLanguage.KOREAN
            "zh", "zh-cn", "zh-tw" -> TranslateLanguage.CHINESE
            "fr" -> TranslateLanguage.FRENCH
            "es" -> TranslateLanguage.SPANISH
            "de" -> TranslateLanguage.GERMAN
            "ru" -> TranslateLanguage.RUSSIAN
            "tr" -> TranslateLanguage.TURKISH
            else -> TranslateLanguage.ENGLISH
        }
    }

    class HttpQuotaException(val code: Int) : RuntimeException("HTTP $code")

    companion object {
        fun langName(code: String): String = when (code.lowercase()) {
            "ar" -> "Arabic"
            "en" -> "English"
            "ja" -> "Japanese"
            "ko" -> "Korean"
            "zh" -> "Chinese"
            "fr" -> "French"
            "es" -> "Spanish"
            "de" -> "German"
            "tr" -> "Turkish"
            else -> "Arabic"
        }

        fun langNameAr(code: String): String = when (code.lowercase()) {
            "auto" -> "اكتشاف اللغة"
            "ar" -> "العربية"
            "en" -> "الإنجليزية"
            "ja" -> "اليابانية"
            "ko" -> "الكورية"
            "zh" -> "الصينية"
            "fr" -> "الفرنسية"
            "es" -> "الإسبانية"
            "de" -> "الألمانية"
            "tr" -> "التركية"
            else -> code
        }
    }
}
