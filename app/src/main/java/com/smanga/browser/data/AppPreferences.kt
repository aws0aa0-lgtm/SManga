package com.smanga.browser.data

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.smanga.browser.BuildConfig
import com.smanga.browser.model.*

class AppPreferences(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("smanga_prefs", Context.MODE_PRIVATE)
    private val gson = Gson()

    fun getTranslationSettings(): TranslationSettings {
        val raw = prefs.getString(KEY_TRANSLATION, null) ?: return TranslationSettings()
        return runCatching { gson.fromJson(raw, TranslationSettings::class.java) }
            .getOrDefault(TranslationSettings())
    }

    fun saveTranslationSettings(settings: TranslationSettings) {
        prefs.edit().putString(KEY_TRANSLATION, gson.toJson(settings)).apply()
    }

    fun getShieldSettings(): ShieldSettings {
        val raw = prefs.getString(KEY_SHIELDS, null) ?: return ShieldSettings()
        return runCatching { gson.fromJson(raw, ShieldSettings::class.java) }
            .getOrDefault(ShieldSettings())
    }

    fun saveShieldSettings(settings: ShieldSettings) {
        prefs.edit().putString(KEY_SHIELDS, gson.toJson(settings)).apply()
    }

    fun getBrowserSettings(): BrowserSettings {
        val raw = prefs.getString(KEY_BROWSER, null) ?: return BrowserSettings()
        return runCatching { gson.fromJson(raw, BrowserSettings::class.java) }
            .getOrDefault(BrowserSettings())
    }

    fun saveBrowserSettings(settings: BrowserSettings) {
        prefs.edit().putString(KEY_BROWSER, gson.toJson(settings)).apply()
    }

    /** Up to 10 rotating AI API keys */
    fun getAiKeys(): MutableList<AiKeyEntry> {
        val raw = prefs.getString(KEY_AI_KEYS, null) ?: return mutableListOf()
        val type = object : TypeToken<MutableList<AiKeyEntry>>() {}.type
        return runCatching { gson.fromJson<MutableList<AiKeyEntry>>(raw, type) }
            .getOrDefault(mutableListOf())
    }

    fun saveAiKeys(keys: List<AiKeyEntry>) {
        val limited = keys.take(MAX_AI_KEYS)
        prefs.edit().putString(KEY_AI_KEYS, gson.toJson(limited)).apply()
    }

    fun getBookmarks(): MutableList<BookmarkItem> {
        val raw = prefs.getString(KEY_BOOKMARKS, null) ?: return mutableListOf()
        val type = object : TypeToken<MutableList<BookmarkItem>>() {}.type
        return runCatching { gson.fromJson<MutableList<BookmarkItem>>(raw, type) }
            .getOrDefault(mutableListOf())
    }

    fun saveBookmarks(items: List<BookmarkItem>) {
        prefs.edit().putString(KEY_BOOKMARKS, gson.toJson(items)).apply()
    }

    fun getHistory(): MutableList<HistoryItem> {
        val raw = prefs.getString(KEY_HISTORY, null) ?: return mutableListOf()
        val type = object : TypeToken<MutableList<HistoryItem>>() {}.type
        return runCatching { gson.fromJson<MutableList<HistoryItem>>(raw, type) }
            .getOrDefault(mutableListOf())
    }

    fun addHistory(title: String, url: String) {
        if (url.isBlank() || url.startsWith("about:")) return
        val list = getHistory()
        list.removeAll { it.url == url }
        list.add(0, HistoryItem(title = title.ifBlank { url }, url = url))
        if (list.size > 500) list.subList(500, list.size).clear()
        prefs.edit().putString(KEY_HISTORY, gson.toJson(list)).apply()
    }

    fun clearHistory() {
        prefs.edit().remove(KEY_HISTORY).apply()
    }

    fun getDownloads(): MutableList<DownloadRecord> {
        val raw = prefs.getString(KEY_DOWNLOADS, null) ?: return mutableListOf()
        val type = object : TypeToken<MutableList<DownloadRecord>>() {}.type
        return runCatching { gson.fromJson<MutableList<DownloadRecord>>(raw, type) }
            .getOrDefault(mutableListOf())
    }

    fun addDownload(record: DownloadRecord) {
        val list = getDownloads()
        list.add(0, record)
        if (list.size > 200) list.subList(200, list.size).clear()
        prefs.edit().putString(KEY_DOWNLOADS, gson.toJson(list)).apply()
    }

    fun getShortcuts(): MutableList<ShortcutItem> {
        val raw = prefs.getString(KEY_SHORTCUTS, null)
        if (raw == null) {
            val defaults = mutableListOf(
                ShortcutItem(title = "Asura Scans", url = "https://asuracomic.net", iconColor = 0xFF2B223C.toInt()),
                ShortcutItem(title = "MangaDex", url = "https://mangadex.org", iconColor = 0xFF3E2A22.toInt()),
                ShortcutItem(title = "WEBTOON", url = "https://www.webtoons.com", iconColor = 0xFF1F3B2B.toInt())
            )
            saveShortcuts(defaults)
            return defaults
        }
        val type = object : TypeToken<MutableList<ShortcutItem>>() {}.type
        return runCatching { gson.fromJson<MutableList<ShortcutItem>>(raw, type) }
            .getOrDefault(mutableListOf())
    }

    fun saveShortcuts(items: List<ShortcutItem>) {
        prefs.edit().putString(KEY_SHORTCUTS, gson.toJson(items)).apply()
    }

    fun getLastTab(): BrowserTab? {
        val raw = prefs.getString(KEY_LAST_TAB, null) ?: return null
        return runCatching { gson.fromJson(raw, BrowserTab::class.java) }.getOrNull()
    }

    fun saveLastTab(tab: BrowserTab?) {
        if (tab == null || tab.isIncognito || tab.url.isBlank()) return
        prefs.edit().putString(KEY_LAST_TAB, gson.toJson(tab)).apply()
    }

    fun shouldShowWhatsNew(): Boolean {
        return prefs.getString(KEY_LAST_VERSION, null) != BuildConfig.VERSION_NAME
    }

    fun markWhatsNewSeen() {
        prefs.edit().putString(KEY_LAST_VERSION, BuildConfig.VERSION_NAME).apply()
    }

    fun getLocalLibraryPaths(): MutableList<String> {
        val raw = prefs.getString(KEY_LOCAL_COMICS, null) ?: return mutableListOf()
        val type = object : TypeToken<MutableList<String>>() {}.type
        return runCatching { gson.fromJson<MutableList<String>>(raw, type) }
            .getOrDefault(mutableListOf())
    }

    fun addLocalLibraryPath(uriStr: String) {
        val list = getLocalLibraryPaths()
        if (!list.contains(uriStr)) {
            list.add(0, uriStr)
            prefs.edit().putString(KEY_LOCAL_COMICS, gson.toJson(list)).apply()
        }
    }

    fun getCustomFilterDomains(): MutableSet<String> {
        return prefs.getStringSet(KEY_CUSTOM_FILTER_DOMAINS, emptySet())?.toMutableSet()
            ?: mutableSetOf()
    }

    fun saveCustomFilterDomains(domains: Set<String>) {
        prefs.edit().putStringSet(KEY_CUSTOM_FILTER_DOMAINS, domains).apply()
    }

    companion object {
        const val MAX_AI_KEYS = 10
        private const val KEY_TRANSLATION = "translation_settings"
        private const val KEY_SHIELDS = "shield_settings"
        private const val KEY_BROWSER = "browser_settings"
        private const val KEY_AI_KEYS = "ai_api_keys"
        private const val KEY_BOOKMARKS = "bookmarks"
        private const val KEY_HISTORY = "history"
        private const val KEY_DOWNLOADS = "downloads"
        private const val KEY_SHORTCUTS = "shortcuts"
        private const val KEY_LAST_TAB = "last_tab"
        private const val KEY_LAST_VERSION = "last_seen_version"
        private const val KEY_LOCAL_COMICS = "local_comics"
        private const val KEY_CUSTOM_FILTER_DOMAINS = "custom_filter_domains"
    }
}
