package com.smanga.browser.translation

import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.smanga.browser.model.TranslationSettings
import kotlinx.coroutines.*
import org.json.JSONObject

/**
 * Live WebView DOM bridge for comic chapter translation:
 *  - Discovers all chapter comic <img> elements (supporting lazy-load data-src/data-original/srcset)
 *  - Optional CSS blur until each image finishes translating
 *  - Replaces <img> in-place with the translated image while preserving original src for instant toggle
 *  - Priority order: viewport-visible images first!
 */
class WebPageTranslatorBridge(
    private val webView: WebView,
    private val pipeline: MangaPagePipeline,
    private val scope: CoroutineScope,
    private val onStatus: (done: Int, total: Int, msg: String) -> Unit
) {
    private val gson = Gson()
    private var translateJob: Job? = null
    private var lastSettings: TranslationSettings? = null

    fun startTranslation(settings: TranslationSettings, forceRetranslate: Boolean = false) {
        lastSettings = settings
        translateJob?.cancel()
        if (forceRetranslate) pipeline.clearCache()

        val blurCss = if (settings.blurBeforeTranslate) "filter: blur(10px); transition: filter 0.25s ease;" else ""

        // Step 1: Discover comic panel images sorted by viewport proximity
        val discoverJs = """
            (function(){
              const imgs = Array.from(document.querySelectorAll('img'));
              const vh = window.innerHeight || 800;
              const candidates = [];
              imgs.forEach((img, idx) => {
                if (!img.dataset.smangaId) {
                  img.dataset.smangaId = 'sm_' + idx + '_' + Math.random().toString(36).slice(2,7);
                }
                const orig = img.dataset.smangaOrig || img.getAttribute('data-src') || img.getAttribute('data-original') || img.getAttribute('data-lazy-src') || img.currentSrc || img.src || '';
                if (!orig || orig.startsWith('data:image/svg') || orig.startsWith('javascript:')) return;
                const r = img.getBoundingClientRect();
                const natW = img.naturalWidth || r.width || 0;
                const natH = img.naturalHeight || r.height || 0;
                // Skip tiny icons, avatars, logos, header buttons
                if (natW < 240 && r.width < 220) return;
                if (natH < 160 && r.height < 140) return;
                if (!img.dataset.smangaOrig) img.dataset.smangaOrig = orig;
                const distFromViewport = Math.abs(r.top - vh * 0.2);
                candidates.push({
                  id: img.dataset.smangaId,
                  url: orig,
                  dist: distFromViewport
                });
                if (${settings.blurBeforeTranslate} && !img.dataset.smangaTranslated) {
                  img.style.cssText += ';${blurCss}';
                }
              });
              candidates.sort((a,b) => a.dist - b.dist);
              return JSON.stringify(candidates);
            })();
        """.trimIndent()

        webView.evaluateJavascript(discoverJs) { rawResult ->
            val unquoted = runCatching { gson.fromJson(rawResult, String::class.java) }.getOrNull()
                ?: return@evaluateJavascript
            val type = object : TypeToken<List<CandidateImg>>() {}.type
            val list: List<CandidateImg> = runCatching { gson.fromJson<List<CandidateImg>>(unquoted, type) }
                .getOrDefault(emptyList())

            if (list.isEmpty()) {
                onStatus(0, 0, "لم يتم العثور على صور فصول في هذه الصفحة")
                return@evaluateJavascript
            }

            val pageUrl = webView.url ?: ""
            val cookies = runCatching { CookieManager.getInstance().getCookie(pageUrl) }.getOrNull()
            val ua = webView.settings.userAgentString

            translateJob = scope.launch {
                var done = 0
                val total = list.size
                onStatus(0, total, "جاري ترجمة $total صفحة...")

                for (item in list) {
                    if (!isActive) break
                    val res = pipeline.translateImageFromUrl(
                        imageUrl = item.url,
                        referer = pageUrl,
                        cookies = cookies,
                        userAgent = ua,
                        settings = settings
                    )
                    done++
                    if (res != null) {
                        val (dataUrl, stats) = res
                        val safeId = JSONObject.quote(item.id)
                        val safeData = JSONObject.quote(dataUrl)
                        withContext(Dispatchers.Main) {
                            webView.evaluateJavascript(
                                """
                                (function(){
                                  const img = document.querySelector('img[data-smanga-id=' + $safeId + ']');
                                  if (img) {
                                    img.dataset.smangaTranslated = $safeData;
                                    img.src = $safeData;
                                    img.removeAttribute('srcset');
                                    img.style.filter = 'none';
                                  }
                                })();
                                """.trimIndent(),
                                null
                            )
                        }
                        val info = if (stats.bubblesFound >= 0) {
                            val gradPart = if (stats.gradientTextCount > 0) "، نص متدرج: ${stats.gradientTextCount}" else ""
                            "تمت ترجمة $done/$total • (${stats.bubblesFound} فقاعة، ترميم فعلي: ${stats.inpaintedGradientCount}$gradPart)"
                        } else {
                            "تمت ترجمة $done/$total (من الذاكرة)"
                        }
                        onStatus(done, total, info)
                    } else {
                        withContext(Dispatchers.Main) {
                            val safeId = JSONObject.quote(item.id)
                            webView.evaluateJavascript(
                                "(function(){const i=document.querySelector('img[data-smanga-id='+$safeId+']');if(i)i.style.filter='none';})();",
                                null
                            )
                        }
                        onStatus(done, total, "تم تجاوز صفحة $done/$total")
                    }
                }
                onStatus(done, total, "اكتملت ترجمة الفصل ($done/$total صفحة)")
            }
        }
    }

    fun discoverComicImages(onFound: (List<CandidateImg>, String, String?, String?) -> Unit) {
        val discoverJs = """
            (function(){
              const imgs = Array.from(document.querySelectorAll('img'));
              const vh = window.innerHeight || 800;
              const candidates = [];
              imgs.forEach((img, idx) => {
                if (!img.dataset.smangaId) {
                  img.dataset.smangaId = 'sm_' + idx + '_' + Math.random().toString(36).slice(2,7);
                }
                const orig = img.dataset.smangaOrig || img.getAttribute('data-src') || img.getAttribute('data-original') || img.getAttribute('data-lazy-src') || img.currentSrc || img.src || '';
                if (!orig || orig.startsWith('data:image/svg') || orig.startsWith('javascript:')) return;
                const r = img.getBoundingClientRect();
                const natW = img.naturalWidth || r.width || 0;
                const natH = img.naturalHeight || r.height || 0;
                if (natW < 240 && r.width < 220) return;
                if (natH < 160 && r.height < 140) return;
                if (!img.dataset.smangaOrig) img.dataset.smangaOrig = orig;
                candidates.push({ id: img.dataset.smangaId, url: orig, dist: Math.abs(r.top - vh * 0.2) });
              });
              candidates.sort((a,b) => a.dist - b.dist);
              return JSON.stringify(candidates);
            })();
        """.trimIndent()
        webView.evaluateJavascript(discoverJs) { raw ->
            val unquoted = runCatching { gson.fromJson(raw, String::class.java) }.getOrNull() ?: return@evaluateJavascript
            val type = object : TypeToken<List<CandidateImg>>() {}.type
            val list = runCatching { gson.fromJson<List<CandidateImg>>(unquoted, type) }.getOrDefault(emptyList())
            val pageUrl = webView.url ?: ""
            val cookies = runCatching { CookieManager.getInstance().getCookie(pageUrl) }.getOrNull()
            onFound(list, pageUrl, cookies, webView.settings.userAgentString)
        }
    }

    fun swapImageByOrigUrl(origUrl: String, dataUrl: String) {
        val safeOrig = JSONObject.quote(origUrl)
        val safeData = JSONObject.quote(dataUrl)
        webView.evaluateJavascript(
            """
            (function(){
              document.querySelectorAll('img[data-smanga-orig=' + $safeOrig + ']').forEach(img => {
                img.dataset.smangaTranslated = $safeData;
                img.src = $safeData;
                img.removeAttribute('srcset');
                img.style.filter = 'none';
              });
            })();
            """.trimIndent(),
            null
        )
    }

    fun toggleOriginal(showOriginal: Boolean) {
        val js = if (showOriginal) {
            """
            (function(){
              document.querySelectorAll('img[data-smanga-orig]').forEach(img => {
                img.src = img.dataset.smangaOrig;
                img.style.filter = 'none';
              });
            })();
            """.trimIndent()
        } else {
            """
            (function(){
              document.querySelectorAll('img[data-smanga-translated]').forEach(img => {
                img.src = img.dataset.smangaTranslated;
                img.style.filter = 'none';
              });
            })();
            """.trimIndent()
        }
        webView.evaluateJavascript(js, null)
    }

    fun cancel() {
        translateJob?.cancel()
    }

    /** Translates visible HTML page text (for non-image articles / descriptions) */
    fun translatePageTextNodes(settings: TranslationSettings) {
        val js = """
            (function(){
              const els = Array.from(document.querySelectorAll('h1,h2,h3,p,li')).slice(0, 60);
              return JSON.stringify(els.map((el, i) => {
                el.dataset.smTxtId = 't_' + i;
                return el.innerText.trim();
              }));
            })();
        """.trimIndent()
        webView.evaluateJavascript(js) { raw ->
            val unquoted = runCatching { gson.fromJson(raw, String::class.java) }.getOrNull() ?: return@evaluateJavascript
            val type = object : TypeToken<List<String>>() {}.type
            val texts = runCatching { gson.fromJson<List<String>>(unquoted, type) }.getOrDefault(emptyList())
            if (texts.isEmpty()) return@evaluateJavascript
            scope.launch {
                val aiKeys = com.smanga.browser.SMangaApp.instance.prefs.getAiKeys()
                val tx = pipeline.translationEngine.translateBatch(texts, settings, aiKeys)
                val safeJson = JSONObject.quote(gson.toJson(tx))
                withContext(Dispatchers.Main) {
                    webView.evaluateJavascript(
                        """
                        (function(){
                          const arr = JSON.parse($safeJson);
                          arr.forEach((t, i) => {
                            const el = document.querySelector('[data-sm-txt-id="t_' + i + '"]');
                            if (el && t) el.innerText = t;
                          });
                        })();
                        """.trimIndent(),
                        null
                    )
                }
            }
        }
    }

    data class CandidateImg(val id: String, val url: String, val dist: Float)

    @JavascriptInterface
    fun onElementPicked(selector: String) {
        // Wired from MainActivity for "حظر جزء" element blocker
    }
}
