package com.smanga.browser.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.smanga.browser.R
import com.smanga.browser.SMangaApp
import com.smanga.browser.databinding.*
import com.smanga.browser.model.*
import com.smanga.browser.translation.TranslationEngine
import java.util.Locale

object BottomSheets {

    fun showWhatsNew(context: Context) {
        val dialog = BottomSheetDialog(context)
        val b = SheetWhatsNewBinding.inflate(LayoutInflater.from(context))
        dialog.setContentView(b.root)
        b.btnClose.setOnClickListener { dialog.dismiss() }
        b.btnClosePill.setOnClickListener { dialog.dismiss() }
        b.btnViewAll.setOnClickListener {
            Toast.makeText(context, "SManga v1.0.34 — محرك OpenCV 4.10 + ML Kit v2 + 10 مفاتيح ذكاء اصطناعي", Toast.LENGTH_LONG).show()
        }
        dialog.show()
    }

    fun showShields(
        context: Context,
        currentHost: String?,
        blockedOnPage: Int,
        onToggleSite: (Boolean) -> Unit,
        onOpenShieldSettings: () -> Unit
    ) {
        val dialog = BottomSheetDialog(context)
        val b = SheetShieldsBinding.inflate(LayoutInflater.from(context))
        dialog.setContentView(b.root)

        val adBlocker = SMangaApp.instance.adBlocker
        val settings = adBlocker.getSettings()
        val enabled = adBlocker.isEnabledForHost(currentHost)

        b.switchSiteShield.isChecked = enabled
        b.tvShieldSiteStatus.text = when {
            currentHost.isNullOrBlank() -> "لا يوجد ما يمكن فلترته في هذه الصفحة"
            enabled && blockedOnPage > 0 -> "تم حظر $blockedOnPage إعلاناً ومُتتبّعاً في $currentHost"
            enabled -> "الحماية مفعّلة في $currentHost"
            else -> "الحماية متوقفة مؤقتاً في $currentHost"
        }

        b.tvShieldTotalBlocked.text = settings.totalBlocked.toString()
        val sec = settings.estimatedTimeSavedMs / 1000.0
        b.tvShieldTimeSaved.text = String.format(Locale.US, "%.1f ثانية", sec)
        b.tvShieldRulesInfo.text = "إجمالي القواعد الفعّالة: ${adBlocker.totalRuleCount()} نطاق"

        b.switchSiteShield.setOnCheckedChangeListener { _, checked ->
            if (!currentHost.isNullOrBlank()) {
                adBlocker.setEnabledForHost(currentHost, checked)
                b.tvShieldSiteStatus.text = if (checked) "الحماية مفعّلة في $currentHost" else "الحماية متوقفة مؤقتاً في $currentHost"
                onToggleSite(checked)
            } else {
                settings.enabled = checked
                adBlocker.updateSettings(settings)
                onToggleSite(checked)
            }
        }

        b.btnShieldSettings.setOnClickListener {
            dialog.dismiss()
            onOpenShieldSettings()
        }

        dialog.show()
    }

    data class MenuAction(
        val iconRes: Int,
        val label: String,
        val enabled: Boolean = true,
        val active: Boolean = false,
        val onClick: () -> Unit
    )

    fun showMenu(
        context: Context,
        canGoBack: Boolean,
        isBookmarked: Boolean,
        isDesktop: Boolean,
        isIncognito: Boolean,
        isAutoScroll: Boolean,
        onBack: () -> Unit,
        onReload: () -> Unit,
        onToggleBookmark: () -> Unit,
        onDesktopToggle: () -> Unit,
        onReaderMode: () -> Unit,
        onExtensionsInfo: () -> Unit,
        onShare: () -> Unit,
        onTranslate: () -> Unit,
        onFindInPage: () -> Unit,
        onBlockElement: () -> Unit,
        onAssistant: () -> Unit,
        onSaveOffline: () -> Unit,
        onIncognitoTab: () -> Unit,
        onNewTab: () -> Unit,
        onAutoScroll: () -> Unit,
        onAddToHome: () -> Unit,
        onOpenBookmarks: () -> Unit,
        onOpenHistory: () -> Unit,
        onOpenDownloads: () -> Unit,
        onOpenReader: () -> Unit,
        onClearData: () -> Unit,
        onOpenSettings: () -> Unit
    ) {
        val dialog = BottomSheetDialog(context)
        val b = SheetMenuBinding.inflate(LayoutInflater.from(context))
        dialog.setContentView(b.root)

        b.menuBtnBack.alpha = if (canGoBack) 1f else 0.4f
        b.menuBtnBack.isEnabled = canGoBack
        b.menuBtnBack.setOnClickListener { dialog.dismiss(); onBack() }
        b.menuBtnReload.setOnClickListener { dialog.dismiss(); onReload() }
        if (isBookmarked) b.menuBtnBookmark.setColorFilter(ContextCompat.getColor(context, R.color.accent_blue))
        b.menuBtnBookmark.setOnClickListener { dialog.dismiss(); onToggleBookmark() }

        val gridActions = listOf(
            MenuAction(R.drawable.ic_desktop, if (isDesktop) "وضع الجوال" else "سطح المكتب", active = isDesktop, onClick = onDesktopToggle),
            MenuAction(R.drawable.ic_comic_book, "وضع القراءة", onClick = onReaderMode),
            MenuAction(R.drawable.ic_sparkle, "المفاتيح (AI)", onClick = onExtensionsInfo),
            MenuAction(R.drawable.ic_add, "الشاشة الرئيسية", onClick = onAddToHome),
            MenuAction(R.drawable.ic_close, "حظر جزء", onClick = onBlockElement),
            MenuAction(R.drawable.ic_search, "بحث", onClick = onFindInPage),
            MenuAction(R.drawable.ic_translate, "ترجمة", onClick = onTranslate),
            MenuAction(R.drawable.ic_share, "مشاركة", onClick = onShare),
            MenuAction(R.drawable.ic_add, "علامة تبويب", onClick = onNewTab),
            MenuAction(R.drawable.ic_incognito, "تصفح متخفّ", active = isIncognito, onClick = onIncognitoTab),
            MenuAction(R.drawable.ic_offline, "حفظ بلا إنترنت", onClick = onSaveOffline),
            MenuAction(R.drawable.ic_sparkle, "المساعد", onClick = onAssistant),
            MenuAction(R.drawable.ic_scroll, "تمرير تلقائي", active = isAutoScroll, onClick = onAutoScroll)
        )

        val dp = context.resources.displayMetrics.density
        for (item in gridActions) {
            val cell = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding((4 * dp).toInt(), (10 * dp).toInt(), (4 * dp).toInt(), (10 * dp).toInt())
                val lp = GridLayout.LayoutParams().apply {
                    width = 0
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                }
                layoutParams = lp
                isClickable = true
                isFocusable = true
                setBackgroundResource(android.R.color.transparent)
                setOnClickListener {
                    dialog.dismiss()
                    item.onClick()
                }
            }
            val icon = ImageView(context).apply {
                setImageResource(item.iconRes)
                layoutParams = LinearLayout.LayoutParams((24 * dp).toInt(), (24 * dp).toInt())
                setColorFilter(
                    if (item.active) ContextCompat.getColor(context, R.color.accent_blue)
                    else ContextCompat.getColor(context, R.color.text_primary)
                )
            }
            val tv = TextView(context).apply {
                text = item.label
                textSize = 11.5f
                gravity = Gravity.CENTER
                setTextColor(
                    if (item.active) ContextCompat.getColor(context, R.color.accent_blue)
                    else ContextCompat.getColor(context, R.color.text_primary)
                )
                setPadding(0, (6 * dp).toInt(), 0, 0)
            }
            cell.addView(icon)
            cell.addView(tv)
            b.menuActionGrid.addView(cell)
        }

        val listItems = listOf(
            Triple(R.drawable.ic_star_outline, "الإشارات المرجعية", onOpenBookmarks),
            Triple(R.drawable.ic_history, "السجل", onOpenHistory),
            Triple(R.drawable.ic_download, "التنزيلات", onOpenDownloads),
            Triple(R.drawable.ic_comic_book, "قارئ القصص المصورة", onOpenReader),
            Triple(R.drawable.ic_trash, "حذف بيانات التصفح", onClearData),
            Triple(R.drawable.ic_settings, "الإعدادات", onOpenSettings)
        )
        for ((iconRes, title, action) in listItems) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((22 * dp).toInt(), (14 * dp).toInt(), (22 * dp).toInt(), (14 * dp).toInt())
                isClickable = true
                setOnClickListener {
                    dialog.dismiss()
                    action()
                }
            }
            val ic = ImageView(context).apply {
                setImageResource(iconRes)
                layoutParams = LinearLayout.LayoutParams((22 * dp).toInt(), (22 * dp).toInt())
                setColorFilter(ContextCompat.getColor(context, R.color.text_primary))
            }
            val tv = TextView(context).apply {
                text = title
                textSize = 15.5f
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                setPadding((16 * dp).toInt(), 0, (16 * dp).toInt(), 0)
            }
            row.addView(ic)
            row.addView(tv)
            b.menuListContainer.addView(row)
        }

        dialog.show()
    }

    fun showTranslate(
        context: Context,
        isCurrentlyShowingOriginal: Boolean,
        onRetranslate: (TranslationSettings) -> Unit,
        onToggleOriginal: (Boolean) -> Unit,
        onOpenAiKeys: () -> Unit,
        onExportNanoBanana: (() -> Unit)? = null,
        onImportNanoBanana: (() -> Unit)? = null
    ) {
        val prefs = SMangaApp.instance.prefs
        val settings = prefs.getTranslationSettings()

        val dialog = BottomSheetDialog(context)
        val b = SheetTranslateBinding.inflate(LayoutInflater.from(context))
        dialog.setContentView(b.root)

        val accentBlue = ContextCompat.getColor(context, R.color.accent_blue)
        val darkOnPill = ContextCompat.getColor(context, R.color.accent_on_pill)
        val textPrimary = ContextCompat.getColor(context, R.color.text_primary)
        val textSecondary = ContextCompat.getColor(context, R.color.text_secondary)
        val dp = context.resources.displayMetrics.density

        fun pillDrawable(selected: Boolean): GradientDrawable {
            return GradientDrawable().apply {
                cornerRadius = 14 * dp
                setColor(if (selected) accentBlue else Color.TRANSPARENT)
            }
        }

        fun refreshLanguages() {
            b.tvSourceLang.text = TranslationEngine.langNameAr(settings.sourceLang)
            b.tvTargetLang.text = TranslationEngine.langNameAr(settings.targetLang)
        }

        fun refreshModeSegment() {
            val m = settings.engineMode
            b.segOnline.background = pillDrawable(m == TranslationEngineMode.ONLINE)
            b.segOnDevice.background = pillDrawable(m == TranslationEngineMode.ON_DEVICE)
            b.segAiKey.background = pillDrawable(m == TranslationEngineMode.AI_KEY)
            b.segOnline.setTextColor(if (m == TranslationEngineMode.ONLINE) darkOnPill else textSecondary)
            b.segOnDevice.setTextColor(if (m == TranslationEngineMode.ON_DEVICE) darkOnPill else textSecondary)
            b.segAiKey.setTextColor(if (m == TranslationEngineMode.AI_KEY) darkOnPill else textSecondary)

            when (m) {
                TranslationEngineMode.ONLINE -> {
                    val hasAiKey = prefs.getAiKeys().any { it.key.isNotBlank() }
                    val hasVision = settings.cloudVisionApiKey.isNotBlank()
                    b.tvProviderName.text = when {
                        hasVision -> "Google Translate + Cloud Vision"
                        hasAiKey -> "Google Translate + AI Vision"
                        else -> "Google Translate (مجاني)"
                    }
                    b.tvProviderSub.text = when {
                        hasVision || hasAiKey -> "محرك قراءة فائق مفعّل للخطوط المائلة والمتكسرة!"
                        else -> "لأقوى قراءة للخطوط المعقدة والمائلة: أضف مفتاح Gemini مجاني أو Cloud Vision."
                    }
                    b.btnChangeProvider.text = if (hasVision || hasAiKey) "إدارة" else "إضافة مفتاح"
                }
                TranslationEngineMode.ON_DEVICE -> {
                    b.tvProviderName.text = "Google ML Kit (محلي)"
                    b.tvProviderSub.text = "ترجمة بدون إنترنت على جهازك (يُحمّل النموذج مرة واحدة)."
                    b.btnChangeProvider.text = "إعداد"
                }
                TranslationEngineMode.AI_KEY -> {
                    val p = AiProvider.entries.find { it.id == settings.aiProviderId } ?: AiProvider.GEMINI
                    val keyCount = prefs.getAiKeys().count { it.key.isNotBlank() }
                    b.tvProviderName.text = p.displayName
                    b.tvProviderSub.text = if (keyCount > 0) {
                        "$keyCount مفاتيح محفوظة — تتبدّل تلقائياً عند نفاد الحصة."
                    } else {
                        "أضف حتى 10 مفاتيح ذكاء اصطناعي خاصة بك."
                    }
                    b.btnChangeProvider.text = "تغيير"
                }
            }
        }

        fun refreshQualityLabel() {
            when (settings.ocrQualityLevel) {
                0 -> {
                    b.tvQualityValue.text = "الأسرع"
                    b.tvQualityDesc.text = "قراءة سريعة واحدة (ML Kit v2): نحو ثانية للصفحة، مناسبة للفصول الواضحة."
                }
                1 -> {
                    b.tvQualityValue.text = "متوازنة"
                    b.tvQualityDesc.text = "تقطيع ذكي + تحسين تباين CLAHE للخطوط المائلة والمتوسطة الصعوبة."
                }
                else -> {
                    val cv = if (settings.cloudVisionApiKey.isNotBlank()) " + Google Cloud Vision" else ""
                    b.tvQualityValue.text = "الدقة القصوى"
                    b.tvQualityDesc.text = "تقطيع متداخل + تحسين حدة + عكس ألوان للخطوط المتكسرة$cv + دعم AI Vision."
                }
            }
        }

        fun refreshCasing() {
            val c = settings.casingMode
            b.caseOrig.background = pillDrawable(c == TextCasingMode.ORIGINAL)
            b.caseUpper.background = pillDrawable(c == TextCasingMode.UPPER)
            b.caseLower.background = pillDrawable(c == TextCasingMode.LOWER)
            b.caseTitle.background = pillDrawable(c == TextCasingMode.TITLE)
            b.caseOrig.setTextColor(if (c == TextCasingMode.ORIGINAL) darkOnPill else textPrimary)
            b.caseUpper.setTextColor(if (c == TextCasingMode.UPPER) darkOnPill else textPrimary)
            b.caseLower.setTextColor(if (c == TextCasingMode.LOWER) darkOnPill else textPrimary)
            b.caseTitle.setTextColor(if (c == TextCasingMode.TITLE) darkOnPill else textPrimary)
        }

        refreshLanguages()
        refreshModeSegment()
        b.switchTranslateImages.isChecked = settings.translateImages
        b.switchRealInpaint.isChecked = settings.useRealInpaintingForGradients
        b.switchMatchGradient.isChecked = settings.matchTextGradient
        b.sliderOcrQuality.value = settings.ocrQualityLevel.toFloat().coerceIn(0f, 2f)
        refreshQualityLabel()
        b.tvFontValue.text = settings.font.labelAr
        b.tvColorValue.text = settings.colorMode.labelAr
        val snappedSize = ((settings.textScalePercent + 5) / 10) * 10
        b.sliderTextSize.value = snappedSize.toFloat().coerceIn(60f, 180f)
        b.tvSizePercent.text = "${settings.textScalePercent}%"
        refreshCasing()
        b.switchBlurBefore.isChecked = settings.blurBeforeTranslate

        var showingOrig = isCurrentlyShowingOriginal
        b.btnShowOriginal.text = if (showingOrig) "عرض الترجمة" else "عرض الأصل"

        val srcCodes = arrayOf("auto", "en", "ko", "ja", "zh", "fr", "es")
        val srcNames = srcCodes.map { TranslationEngine.langNameAr(it) }.toTypedArray()
        b.btnSourceLang.setOnClickListener {
            AlertDialog.Builder(context)
                .setTitle("اللغة الأصلية")
                .setItems(srcNames) { _, idx ->
                    settings.sourceLang = srcCodes[idx]
                    prefs.saveTranslationSettings(settings)
                    refreshLanguages()
                }.show()
        }

        val dstCodes = arrayOf("ar", "en", "fr", "es", "de", "tr")
        val dstNames = dstCodes.map { TranslationEngine.langNameAr(it) }.toTypedArray()
        b.btnTargetLang.setOnClickListener {
            AlertDialog.Builder(context)
                .setTitle("الترجمة إلى")
                .setItems(dstNames) { _, idx ->
                    settings.targetLang = dstCodes[idx]
                    prefs.saveTranslationSettings(settings)
                    refreshLanguages()
                }.show()
        }

        b.btnSwapLangs.setOnClickListener {
            if (settings.sourceLang != "auto") {
                val tmp = settings.sourceLang
                settings.sourceLang = settings.targetLang
                settings.targetLang = tmp
                prefs.saveTranslationSettings(settings)
                refreshLanguages()
            }
        }

        b.segOnline.setOnClickListener {
            settings.engineMode = TranslationEngineMode.ONLINE
            prefs.saveTranslationSettings(settings)
            refreshModeSegment()
        }
        b.segOnDevice.setOnClickListener {
            settings.engineMode = TranslationEngineMode.ON_DEVICE
            prefs.saveTranslationSettings(settings)
            refreshModeSegment()
        }
        b.segAiKey.setOnClickListener {
            settings.engineMode = TranslationEngineMode.AI_KEY
            prefs.saveTranslationSettings(settings)
            refreshModeSegment()
        }

        b.btnChangeProvider.setOnClickListener {
            dialog.dismiss()
            onOpenAiKeys()
        }
        b.cardProvider.setOnClickListener {
            dialog.dismiss()
            onOpenAiKeys()
        }

        b.switchTranslateImages.setOnCheckedChangeListener { _, v ->
            settings.translateImages = v
            prefs.saveTranslationSettings(settings)
        }
        b.switchRealInpaint.setOnCheckedChangeListener { _, v ->
            settings.useRealInpaintingForGradients = v
            prefs.saveTranslationSettings(settings)
        }
        b.switchMatchGradient.setOnCheckedChangeListener { _, v ->
            settings.matchTextGradient = v
            prefs.saveTranslationSettings(settings)
        }
        b.sliderOcrQuality.addOnChangeListener { _, value, _ ->
            settings.ocrQualityLevel = value.toInt().coerceIn(0, 2)
            prefs.saveTranslationSettings(settings)
            refreshQualityLabel()
        }

        b.rowFont.setOnClickListener {
            val fonts = TranslationFont.entries
            AlertDialog.Builder(context)
                .setTitle("خط الترجمة")
                .setItems(fonts.map { it.labelAr }.toTypedArray()) { _, i ->
                    settings.font = fonts[i]
                    prefs.saveTranslationSettings(settings)
                    b.tvFontValue.text = settings.font.labelAr
                }.show()
        }

        b.rowColor.setOnClickListener {
            val cols = TranslationColorMode.entries
            AlertDialog.Builder(context)
                .setTitle("لون الترجمة")
                .setItems(cols.map { it.labelAr }.toTypedArray()) { _, i ->
                    settings.colorMode = cols[i]
                    prefs.saveTranslationSettings(settings)
                    b.tvColorValue.text = settings.colorMode.labelAr
                }.show()
        }

        b.sliderTextSize.addOnChangeListener { _, value, _ ->
            settings.textScalePercent = value.toInt()
            b.tvSizePercent.text = "${settings.textScalePercent}%"
            prefs.saveTranslationSettings(settings)
        }

        b.caseOrig.setOnClickListener {
            settings.casingMode = TextCasingMode.ORIGINAL; prefs.saveTranslationSettings(settings); refreshCasing()
        }
        b.caseUpper.setOnClickListener {
            settings.casingMode = TextCasingMode.UPPER; prefs.saveTranslationSettings(settings); refreshCasing()
        }
        b.caseLower.setOnClickListener {
            settings.casingMode = TextCasingMode.LOWER; prefs.saveTranslationSettings(settings); refreshCasing()
        }
        b.caseTitle.setOnClickListener {
            settings.casingMode = TextCasingMode.TITLE; prefs.saveTranslationSettings(settings); refreshCasing()
        }

        b.switchBlurBefore.setOnCheckedChangeListener { _, v ->
            settings.blurBeforeTranslate = v
            prefs.saveTranslationSettings(settings)
        }

        b.btnNbExport.setOnClickListener {
            dialog.dismiss()
            onExportNanoBanana?.invoke()
        }
        b.btnNbImport.setOnClickListener {
            dialog.dismiss()
            onImportNanoBanana?.invoke()
        }

        b.btnRetranslate.setOnClickListener {
            prefs.saveTranslationSettings(settings)
            dialog.dismiss()
            onRetranslate(settings)
        }

        b.btnShowOriginal.setOnClickListener {
            showingOrig = !showingOrig
            b.btnShowOriginal.text = if (showingOrig) "عرض الترجمة" else "عرض الأصل"
            onToggleOriginal(showingOrig)
            dialog.dismiss()
        }

        dialog.show()
    }

    fun showTabs(
        context: Context,
        tabs: List<BrowserTab>,
        activeTabId: String,
        onSelectTab: (String) -> Unit,
        onCloseTab: (String) -> Unit,
        onNewTab: (Boolean) -> Unit
    ) {
        val dialog = BottomSheetDialog(context)
        val b = SheetTabsBinding.inflate(LayoutInflater.from(context))
        dialog.setContentView(b.root)

        val dp = context.resources.displayMetrics.density
        b.tvTabsHeader.text = "علامات التبويب (${tabs.size})"

        b.btnNewNormalTab.setOnClickListener {
            dialog.dismiss()
            onNewTab(false)
        }
        b.btnNewIncognitoTab.setOnClickListener {
            dialog.dismiss()
            onNewTab(true)
        }

        for (tab in tabs) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_sheet_card)
                setPadding((14 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt())
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * dp).toInt() }
                layoutParams = lp
                setOnClickListener {
                    dialog.dismiss()
                    onSelectTab(tab.id)
                }
            }

            if (tab.id == activeTabId) {
                row.background = GradientDrawable().apply {
                    cornerRadius = 18 * dp
                    setColor(ContextCompat.getColor(context, R.color.accent_chip_bg))
                    setStroke((1.5f * dp).toInt(), ContextCompat.getColor(context, R.color.accent_blue))
                }
            }

            val icon = ImageView(context).apply {
                setImageResource(if (tab.isIncognito) R.drawable.ic_incognito else R.drawable.ic_smanga_logo)
                layoutParams = LinearLayout.LayoutParams((26 * dp).toInt(), (26 * dp).toInt())
            }
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = (12 * dp).toInt()
                    marginEnd = (8 * dp).toInt()
                }
            }
            val tvTitle = TextView(context).apply {
                text = tab.title.ifBlank { "علامة تبويب جديدة" }
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                textSize = 14.5f
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            }
            val tvUrl = TextView(context).apply {
                text = if (tab.url.isBlank()) "الصفحة الرئيسية" else tab.url
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                textSize = 11.5f
                setTextColor(
                    if (tab.isIncognito) ContextCompat.getColor(context, R.color.incognito_accent)
                    else ContextCompat.getColor(context, R.color.text_secondary)
                )
            }
            textCol.addView(tvTitle)
            textCol.addView(tvUrl)

            val closeBtn = ImageButton(context).apply {
                setImageResource(R.drawable.ic_close)
                setBackgroundColor(Color.TRANSPARENT)
                setColorFilter(ContextCompat.getColor(context, R.color.text_secondary))
                layoutParams = LinearLayout.LayoutParams((36 * dp).toInt(), (36 * dp).toInt())
                setOnClickListener {
                    dialog.dismiss()
                    onCloseTab(tab.id)
                }
            }

            row.addView(icon)
            row.addView(textCol)
            row.addView(closeBtn)
            b.tabsListContainer.addView(row)
        }

        dialog.show()
    }
}
