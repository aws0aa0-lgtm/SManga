package com.smanga.browser.ui

import android.content.Context
import android.text.InputType
import android.view.Gravity
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.smanga.browser.R
import com.smanga.browser.SMangaApp
import com.smanga.browser.data.AppPreferences
import com.smanga.browser.model.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

object AppDialogs {

    /**
     * Manages up to 10 rotating AI API keys (Gemini, OpenAI, OpenRouter, Groq, DeepSeek, Custom)
     * plus optional Google Cloud Vision API key for Google Translate-grade OCR on broken/italic fonts!
     */
    fun showAiKeysAndOcrDialog(context: Context, onSaved: () -> Unit) {
        val prefs = SMangaApp.instance.prefs
        val settings = prefs.getTranslationSettings()
        val keys = prefs.getAiKeys()
        val dp = context.resources.displayMetrics.density

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * dp).toInt(), (12 * dp).toInt(), (18 * dp).toInt(), (12 * dp).toInt())
        }

        // Provider Picker
        val tvP = TextView(context).apply {
            text = "مزوّد الذكاء الاصطناعي:"
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            textSize = 13f
        }
        root.addView(tvP)

        val providers = AiProvider.entries
        val spinnerProvider = Spinner(context).apply {
            adapter = ArrayAdapter(
                context,
                android.R.layout.simple_spinner_dropdown_item,
                providers.map { it.displayName }
            )
            setSelection(providers.indexOfFirst { it.id == settings.aiProviderId }.coerceAtLeast(0))
        }
        root.addView(spinnerProvider)

        val etModel = EditText(context).apply {
            hint = "اسم النموذج (اتركه فارغاً للافتراضي)"
            setText(settings.aiModelOverride)
            textSize = 13.5f
        }
        root.addView(etModel)

        val etCustomUrl = EditText(context).apply {
            hint = "رابط API مخصص (للمزوّد المخصص فقط)"
            setText(settings.customBaseUrl)
            textSize = 13f
        }
        root.addView(etCustomUrl)

        val divider = TextView(context).apply {
            text = "\nمفاتيح الذكاء الاصطناعي (يدعم صيغة AQ. الجديدة و AIza — حتى 10 مفاتيح):"
            setTextColor(ContextCompat.getColor(context, R.color.accent_blue))
            textSize = 13.5f
        }
        root.addView(divider)

        val keyInputs = mutableListOf<EditText>()
        for (i in 0 until AppPreferences.MAX_AI_KEYS) {
            val existing = keys.getOrNull(i)
            val et = EditText(context).apply {
                hint = "مفتاح API #${i + 1}" + if (existing != null && existing.failCount > 0) " (أخطاء: ${existing.failCount})" else ""
                setText(existing?.key ?: "")
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                textSize = 13f
                isSingleLine = true
            }
            keyInputs.add(et)
            root.addView(et)
        }

        // Google Cloud Vision API key for Google Translate-grade OCR!
        val tvVision = TextView(context).apply {
            text = "\nمفتاح Google Cloud Vision (اختياري — أقوى محرك لاكتشاف الخطوط المائلة والمتكسرة مثل ترجمة جوجل):"
            setTextColor(ContextCompat.getColor(context, R.color.accent_blue))
            textSize = 12.5f
        }
        root.addView(tvVision)

        val etVision = EditText(context).apply {
            hint = "AIzaSy... / AQ... (Cloud Vision API Key)"
            setText(settings.cloudVisionApiKey)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            textSize = 13f
            isSingleLine = true
        }
        root.addView(etVision)

        val scroll = ScrollView(context).apply { addView(root) }

        AlertDialog.Builder(context)
            .setTitle("إدارة المفاتيح ومحرك القراءة")
            .setView(scroll)
            .setPositiveButton("حفظ") { _, _ ->
                val chosenProvider = providers[spinnerProvider.selectedItemPosition]
                settings.aiProviderId = chosenProvider.id
                settings.aiModelOverride = etModel.text.toString().trim()
                settings.customBaseUrl = etCustomUrl.text.toString().trim()
                settings.cloudVisionApiKey = etVision.text.toString().trim()
                prefs.saveTranslationSettings(settings)

                val newKeys = keyInputs.mapIndexedNotNull { idx, et ->
                    val k = et.text.toString().trim()
                    if (k.isBlank()) null
                    else AiKeyEntry(
                        key = k,
                        label = "Key #${idx + 1}",
                        providerId = chosenProvider.id
                    )
                }
                prefs.saveAiKeys(newKeys)
                Toast.makeText(context, "تم حفظ ${newKeys.size} مفاتيح ذكاء اصطناعي", Toast.LENGTH_SHORT).show()
                onSaved()
            }
            .setNeutralButton("اختبار المفتاح #1") { _, _ ->
                val k = keyInputs[0].text.toString().trim()
                if (k.isBlank()) {
                    Toast.makeText(context, "أدخل المفتاح #1 أولاً", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "جاري اختبار المفتاح...", Toast.LENGTH_SHORT).show()
                    val model = etModel.text.toString().trim()
                    val engine = com.smanga.browser.translation.TranslationEngine()
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
                        val res = engine.testGeminiKey(k, model)
                        Toast.makeText(
                            context,
                            res.getOrElse { "فشل الاختبار: ${it.message}" },
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    fun showAddShortcutDialog(context: Context, onAdded: (ShortcutItem) -> Unit) {
        val dp = context.resources.displayMetrics.density
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (10 * dp).toInt(), (20 * dp).toInt(), (4 * dp).toInt())
        }
        val etName = EditText(context).apply { hint = "اسم الموقع (مثال: Asura Scans)" }
        val etUrl = EditText(context).apply {
            hint = "https://..."
            inputType = InputType.TYPE_TEXT_VARIATION_URI
        }
        box.addView(etName)
        box.addView(etUrl)

        AlertDialog.Builder(context)
            .setTitle("اختصار جديد")
            .setView(box)
            .setPositiveButton("إضافة") { _, _ ->
                val name = etName.text.toString().trim()
                var url = etUrl.text.toString().trim()
                if (url.isNotBlank()) {
                    if (!url.startsWith("http://") && !url.startsWith("https://")) url = "https://$url"
                    val item = ShortcutItem(title = name.ifBlank { url }, url = url)
                    val list = SMangaApp.instance.prefs.getShortcuts()
                    list.add(item)
                    SMangaApp.instance.prefs.saveShortcuts(list)
                    onAdded(item)
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    fun showBookmarksDialog(context: Context, onOpenUrl: (String) -> Unit) {
        val prefs = SMangaApp.instance.prefs
        val items = prefs.getBookmarks()
        if (items.isEmpty()) {
            Toast.makeText(context, "لا توجد إشارات مرجعية بعد", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = items.map { "${it.title}\n${it.url}" }.toTypedArray()
        AlertDialog.Builder(context)
            .setTitle("الإشارات المرجعية (${items.size})")
            .setItems(labels) { _, i -> onOpenUrl(items[i].url) }
            .setNegativeButton("إغلاق", null)
            .setNeutralButton("مسح الكل") { _, _ ->
                prefs.saveBookmarks(emptyList())
                Toast.makeText(context, "تم مسح الإشارات المرجعية", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    fun showHistoryDialog(context: Context, onOpenUrl: (String) -> Unit) {
        val prefs = SMangaApp.instance.prefs
        val items = prefs.getHistory()
        if (items.isEmpty()) {
            Toast.makeText(context, "السجل فارغ", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = items.map { "${it.title}\n${it.url}" }.toTypedArray()
        AlertDialog.Builder(context)
            .setTitle("السجل (${items.size})")
            .setItems(labels) { _, i -> onOpenUrl(items[i].url) }
            .setNegativeButton("إغلاق", null)
            .setNeutralButton("مسح السجل") { _, _ ->
                prefs.clearHistory()
                Toast.makeText(context, "تم مسح السجل", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    fun showDownloadsDialog(context: Context, onOpenUrl: (String) -> Unit) {
        val items = SMangaApp.instance.prefs.getDownloads()
        if (items.isEmpty()) {
            Toast.makeText(context, "لا توجد تنزيلات مسجلة بعد", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = items.map { "${it.title}\n${it.localPath}" }.toTypedArray()
        AlertDialog.Builder(context)
            .setTitle("التنزيلات (${items.size})")
            .setItems(labels) { _, i -> onOpenUrl(items[i].url) }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    fun showShieldSettingsDialog(context: Context, scope: CoroutineScope) {
        val adBlocker = SMangaApp.instance.adBlocker
        val s = adBlocker.getSettings()
        val labels = arrayOf(
            "تفعيل مانع الإعلانات الشامل",
            "حظر أدوات التتبع (Trackers)",
            "حظر النوافذ المنبثقة وإعادة التوجيه",
            "الإخفاء التجميلي للعناصر الإعلانية (CSS)",
            "تجاوز كواشف مانع الإعلانات"
        )
        val checked = booleanArrayOf(
            s.enabled, s.blockTrackers, s.blockPopups, s.cosmeticFiltering, s.antiAdblockBypass
        )
        AlertDialog.Builder(context)
            .setTitle("إعدادات الدروع (${adBlocker.totalRuleCount()} نطاق)")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("حفظ") { _, _ ->
                s.enabled = checked[0]
                s.blockTrackers = checked[1]
                s.blockPopups = checked[2]
                s.cosmeticFiltering = checked[3]
                s.antiAdblockBypass = checked[4]
                adBlocker.updateSettings(s)
                Toast.makeText(context, "تم حفظ إعدادات الدروع", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("تحديث قوائم EasyList") { _, _ ->
                Toast.makeText(context, "جاري تحديث قوائم الحظر الحية...", Toast.LENGTH_SHORT).show()
                scope.launch {
                    val res = adBlocker.updateRemoteFilterLists()
                    res.onSuccess { count ->
                        Toast.makeText(context, "تم تحميل $count نطاق إعلاني جديد!", Toast.LENGTH_LONG).show()
                    }.onFailure {
                        Toast.makeText(context, "تعذر التحديث الآن: ${it.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    fun showBrowserSettingsDialog(context: Context, onOpenAiKeys: () -> Unit) {
        val prefs = SMangaApp.instance.prefs
        val bs = prefs.getBrowserSettings()
        val dp = context.resources.displayMetrics.density
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (10 * dp).toInt(), (20 * dp).toInt(), (4 * dp).toInt())
        }
        val engines = arrayOf("Google", "DuckDuckGo", "Bing", "Brave Search")
        val urls = arrayOf(
            "https://www.google.com/search?q=",
            "https://duckduckgo.com/?q=",
            "https://www.bing.com/search?q=",
            "https://search.brave.com/search?q="
        )
        val tv = TextView(context).apply { text = "محرك البحث الافتراضي:" }
        val sp = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, engines)
            setSelection(engines.indexOf(bs.searchEngineName).coerceAtLeast(0))
        }
        val tvK = TextView(context).apply {
            text = "\nإعدادات خادم Komga (للقارئ):"
            gravity = Gravity.START
        }
        val etKomga = EditText(context).apply {
            hint = "http://your-komga-server:25600"
            setText(bs.komgaServerUrl)
        }
        val btnKeys = Button(context).apply {
            text = "إدارة مفاتيح الذكاء الاصطناعي و Cloud Vision"
            setOnClickListener { onOpenAiKeys() }
        }
        box.addView(tv); box.addView(sp); box.addView(tvK); box.addView(etKomga); box.addView(btnKeys)

        AlertDialog.Builder(context)
            .setTitle("إعدادات SManga")
            .setView(box)
            .setPositiveButton("حفظ") { _, _ ->
                val idx = sp.selectedItemPosition
                bs.searchEngineName = engines[idx]
                bs.searchEngineUrl = urls[idx]
                bs.komgaServerUrl = etKomga.text.toString().trim()
                prefs.saveBrowserSettings(bs)
                Toast.makeText(context, "تم حفظ الإعدادات", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }
}
