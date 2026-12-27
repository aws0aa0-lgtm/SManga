package com.smanga.browser.adblock

import android.content.Context
import android.net.Uri
import android.webkit.WebResourceResponse
import com.smanga.browser.data.AppPreferences
import com.smanga.browser.model.ShieldSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class AdBlockerEngine(
    private val context: Context,
    private val prefs: AppPreferences
) {
    private val extraBlockedDomains = ConcurrentHashMap.newKeySet<String>()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var settings: ShieldSettings = prefs.getShieldSettings()

    init {
        extraBlockedDomains.addAll(prefs.getCustomFilterDomains())
        loadCachedFilterFile()
    }

    fun getSettings(): ShieldSettings = settings

    fun updateSettings(updated: ShieldSettings) {
        settings = updated
        prefs.saveShieldSettings(updated)
    }

    fun isEnabledForHost(host: String?): Boolean {
        if (!settings.enabled) return false
        if (host.isNullOrBlank()) return true
        val clean = normalizeHost(host)
        return !settings.disabledHosts.contains(clean)
    }

    fun setEnabledForHost(host: String, enabled: Boolean) {
        val clean = normalizeHost(host)
        if (enabled) {
            settings.disabledHosts.remove(clean)
        } else {
            settings.disabledHosts.add(clean)
        }
        prefs.saveShieldSettings(settings)
    }

    fun addCustomSelector(host: String, selector: String) {
        val clean = normalizeHost(host)
        val list = settings.customBlockedSelectors.getOrPut(clean) { mutableListOf() }
        if (!list.contains(selector)) {
            list.add(selector)
            prefs.saveShieldSettings(settings)
        }
    }

    fun getCustomSelectorsForHost(host: String?): List<String> {
        if (host.isNullOrBlank()) return emptyList()
        return settings.customBlockedSelectors[normalizeHost(host)] ?: emptyList()
    }

    fun addCustomDomain(domain: String) {
        val clean = normalizeHost(domain)
        if (clean.isNotBlank()) {
            extraBlockedDomains.add(clean)
            prefs.saveCustomFilterDomains(extraBlockedDomains)
        }
    }

    /**
     * Checks whether a network request should be blocked by SManga Shields.
     * Never blocks first-party document navigations or image assets of manga chapters.
     */
    fun shouldBlock(requestUrl: String, pageHost: String?, isMainFrame: Boolean): Boolean {
        if (isMainFrame) return false
        if (!isEnabledForHost(pageHost)) return false

        val uri = runCatching { Uri.parse(requestUrl) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false

        val reqHost = normalizeHost(uri.host ?: return false)
        val lowerUrl = requestUrl.lowercase()

        // Never block obvious chapter image CDNs of the same root domain unless explicitly listed
        val isTracker = matchesDomainSet(reqHost, AdBlockRules.TRACKER_DOMAINS)
        if (isTracker && !settings.blockTrackers) return false

        val isAdDomain = isTracker ||
            matchesDomainSet(reqHost, AdBlockRules.AD_DOMAINS) ||
            matchesDomainSet(reqHost, extraBlockedDomains)

        if (isAdDomain) {
            recordBlock(lowerUrl)
            return true
        }

        // URL path pattern matching (skip same-host comic chapter images)
        val sameSite = !pageHost.isNullOrBlank() && reqHost.endsWith(extractRootDomain(pageHost))
        if (!sameSite || lowerUrl.contains(".js") || lowerUrl.contains("ads")) {
            for (pattern in AdBlockRules.URL_PATH_PATTERNS) {
                if (lowerUrl.contains(pattern)) {
                    // Don't accidentally block a legitimate manga page image named /chapter-ads/
                    if (isImageExtension(lowerUrl) && sameSite) continue
                    recordBlock(lowerUrl)
                    return true
                }
            }
        }
        return false
    }

    fun emptyBlockedResponse(requestUrl: String): WebResourceResponse {
        val lower = requestUrl.lowercase()
        return when {
            lower.endsWith(".js") || lower.contains(".js?") -> {
                WebResourceResponse(
                    "application/javascript",
                    "UTF-8",
                    ByteArrayInputStream("/* SManga Shield blocked */".toByteArray())
                )
            }
            lower.endsWith(".css") || lower.contains(".css?") -> {
                WebResourceResponse(
                    "text/css",
                    "UTF-8",
                    ByteArrayInputStream("".toByteArray())
                )
            }
            lower.endsWith(".gif") || lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".webp") -> {
                // 1x1 transparent GIF
                val gif = byteArrayOf(
                    0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 1, 0, 1, 0, 0x80.toByte(), 0, 0,
                    0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x21, 0xF9.toByte(),
                    4, 1, 0, 0, 0, 0, 0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, 0x44, 1, 0, 0x3B
                )
                WebResourceResponse("image/gif", "binary", ByteArrayInputStream(gif))
            }
            else -> {
                WebResourceResponse(
                    "text/plain",
                    "UTF-8",
                    ByteArrayInputStream(ByteArray(0))
                )
            }
        }
    }

    private fun recordBlock(lowerUrl: String) {
        val estBytes = when {
            lowerUrl.contains(".js") -> 58_000L
            lowerUrl.contains("banner") || lowerUrl.contains(".png") || lowerUrl.contains(".jpg") || lowerUrl.contains(".gif") -> 42_000L
            lowerUrl.contains("analytics") || lowerUrl.contains("pixel") -> 8_500L
            else -> 28_000L
        }
        val estMs = when {
            lowerUrl.contains(".js") -> 95L
            else -> 42L
        }
        synchronized(this) {
            settings.totalBlocked += 1
            settings.estimatedBytesSaved += estBytes
            settings.estimatedTimeSavedMs += estMs
            // Save every 5 blocks to avoid excessive disk I/O
            if (settings.totalBlocked % 5L == 0L) {
                prefs.saveShieldSettings(settings)
            }
        }
    }

    fun flushStats() {
        prefs.saveShieldSettings(settings)
    }

    fun buildShieldInjectionJs(pageHost: String?): String {
        if (!isEnabledForHost(pageHost)) return ""
        val sb = StringBuilder()
        sb.append("(function(){")
        if (settings.blockPopups) {
            sb.append(
                """
                if(!window.__smangaPopupShield){
                  window.__smangaPopupShield=true;
                  const origOpen=window.open;
                  window.open=function(u,n,f){
                    if(!u) return null;
                    try{
                      const h=new URL(u,location.href).hostname.toLowerCase();
                      if(h!==location.hostname.toLowerCase() && (u.includes('ad')||u.includes('pop')||u.includes('click')||u.includes('track')||u.includes('redirect')||u.includes('cpm'))){
                        return null;
                      }
                    }catch(e){return null;}
                    return origOpen ? origOpen.call(window,u,n,f) : null;
                  };
                  document.addEventListener('click',function(e){
                    const a=e.target && e.target.closest ? e.target.closest('a') : null;
                    if(a && a.getAttribute('target')==='_blank'){
                      const href=(a.getAttribute('href')||'').toLowerCase();
                      if(href.includes('effectivegatecpm')||href.includes('popads')||href.includes('adsterra')||href.includes('propeller')||href.includes('exoclick')){
                        e.preventDefault(); e.stopPropagation();
                      }
                    }
                  },true);
                }
                """.trimIndent()
            )
        }
        if (settings.cosmeticFiltering) {
            val extra = getCustomSelectorsForHost(pageHost)
                .joinToString(",") { it.replace("'", "\\'") }
            val css = buildString {
                append(AdBlockRules.COSMETIC_CSS.replace("\n", " ").replace("'", "\\'"))
                if (extra.isNotBlank()) {
                    append(" $extra { display:none !important; visibility:hidden !important; }")
                }
            }
            sb.append(
                """
                if(!document.getElementById('__smanga_cosmetic')){
                  const st=document.createElement('style');
                  st.id='__smanga_cosmetic';
                  st.textContent='$css';
                  (document.head||document.documentElement).appendChild(st);
                }
                """.trimIndent()
            )
        }
        if (settings.antiAdblockBypass) {
            sb.append(
                """
                try{
                  window.canRunAds=true;
                  window.isAdBlockActive=false;
                  window.adblock=false;
                }catch(e){}
                """.trimIndent()
            )
        }
        sb.append("})();")
        return sb.toString()
    }

    /** Downloads live community hosts filter list (StevenBlack / AdAway) and caches it locally */
    suspend fun updateRemoteFilterLists(): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val urls = listOf(
                "https://adaway.org/hosts.txt",
                "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=hosts&showintro=0&mimetype=plaintext"
            )
            val parsed = hashSetOf<String>()
            for (url in urls) {
                try {
                    val req = Request.Builder().url(url).build()
                    httpClient.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            resp.body?.string()?.lineSequence()?.forEach { line ->
                                val t = line.trim()
                                if (t.isEmpty() || t.startsWith("#")) return@forEach
                                val parts = t.split(Regex("\\s+"))
                                if (parts.size >= 2 && (parts[0] == "127.0.0.1" || parts[0] == "0.0.0.0")) {
                                    val domain = normalizeHost(parts[1])
                                    if (domain.contains(".") && domain != "localhost") {
                                        parsed.add(domain)
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }
            if (parsed.isEmpty()) throw IllegalStateException("تعذر تحميل قوائم الحظر الآن")
            extraBlockedDomains.addAll(parsed)
            context.openFileOutput(FILTER_CACHE_FILE, Context.MODE_PRIVATE).bufferedWriter().use { w ->
                parsed.forEach { w.appendLine(it) }
            }
            parsed.size
        }
    }

    private fun loadCachedFilterFile() {
        runCatching {
            val file = context.getFileStreamPath(FILTER_CACHE_FILE)
            if (file.exists()) {
                file.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        val d = line.trim()
                        if (d.isNotEmpty()) extraBlockedDomains.add(d)
                    }
                }
            }
        }
    }

    fun totalRuleCount(): Int = AdBlockRules.AD_DOMAINS.size + extraBlockedDomains.size

    private fun matchesDomainSet(host: String, set: Set<String>): Boolean {
        if (set.contains(host)) return true
        var idx = host.indexOf('.')
        while (idx != -1 && idx < host.length - 1) {
            val parent = host.substring(idx + 1)
            if (set.contains(parent)) return true
            idx = host.indexOf('.', idx + 1)
        }
        return false
    }

    private fun isImageExtension(lowerUrl: String): Boolean {
        val clean = lowerUrl.substringBefore('?')
        return clean.endsWith(".jpg") || clean.endsWith(".jpeg") ||
            clean.endsWith(".png") || clean.endsWith(".webp") || clean.endsWith(".avif")
    }

    private fun normalizeHost(host: String): String {
        return host.trim().lowercase().removePrefix("www.")
    }

    private fun extractRootDomain(host: String): String {
        val parts = normalizeHost(host).split(".")
        return if (parts.size >= 2) "${parts[parts.size - 2]}.${parts[parts.size - 1]}" else host
    }

    companion object {
        private const val FILTER_CACHE_FILE = "smanga_extra_hosts.txt"
    }
}
