package com.smanga.browser.ui

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.*
import android.text.TextUtils
import android.util.Base64
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.*
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.smanga.browser.R
import com.smanga.browser.SMangaApp
import com.smanga.browser.databinding.ActivityMainBinding
import com.smanga.browser.model.BookmarkItem
import com.smanga.browser.model.BrowserTab
import com.smanga.browser.model.DownloadRecord
import com.smanga.browser.model.TranslationSettings
import com.smanga.browser.translation.MangaPagePipeline
import com.smanga.browser.translation.WebPageTranslatorBridge
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLEncoder
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val prefs get() = SMangaApp.instance.prefs
    private val adBlocker get() = SMangaApp.instance.adBlocker

    private val tabs = mutableListOf<BrowserTab>()
    private val webViews = mutableMapOf<String, WebView>()
    private val bridges = mutableMapOf<String, WebPageTranslatorBridge>()
    private val pipeline = MangaPagePipeline()
    private val nanoBanana = com.smanga.browser.translation.NanoBananaBridge()
    private val nbOriginalBitmaps = mutableMapOf<String, Bitmap>()
    private var activeTabId: String = ""

    private val pickReturnedSheetLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) importNanoBananaReturnedSheet(uri)
    }

    private var autoScrollHandler = Handler(Looper.getMainLooper())
    private var autoScrollRunning = false
    private val autoScrollRunnable = object : Runnable {
        override fun run() {
            if (!autoScrollRunning) return
            val wv = currentWebView()
            val spd = prefs.getBrowserSettings().autoScrollSpeedPx.coerceIn(4, 30)
            wv?.scrollBy(0, spd)
            autoScrollHandler.postDelayed(this, 24)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Fix Android 15+ edge-to-edge: prevent overlap with status bar clock/battery and bottom nav buttons!
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { view, windowInsets ->
            val bars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            windowInsets
        }

        setupListeners()
        setupBackNavigation()
        renderShortcuts()
        refreshNtpStats()
        refreshContinueCard()

        // Create initial tab or handle VIEW intent
        val incomingUrl = intent?.data?.toString()
        createNewTab(isIncognito = false, initialUrl = incomingUrl)

        if (prefs.shouldShowWhatsNew()) {
            binding.root.post {
                BottomSheets.showWhatsNew(this)
                prefs.markWhatsNewSeen()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val url = intent.data?.toString()
        if (!url.isNullOrBlank()) {
            navigateCurrentTab(url)
        }
    }

    private fun setupListeners() {
        // Omnibox Enter/Go
        binding.etOmnibox.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                val q = binding.etOmnibox.text.toString().trim()
                if (q.isNotEmpty()) {
                    hideKeyboard()
                    navigateCurrentTab(resolveInputToUrl(q))
                }
                true
            } else false
        }

        binding.btnOmniboxAction.setOnClickListener {
            val wv = currentWebView() ?: return@setOnClickListener
            if (wv.progress < 100) wv.stopLoading() else wv.reload()
        }

        // Shield button (Bottom sheet)
        binding.btnShield.setOnClickListener {
            val tab = currentTab() ?: return@setOnClickListener
            val host = extractHost(tab.url)
            BottomSheets.showShields(
                context = this,
                currentHost = host,
                blockedOnPage = tab.blockedOnPage,
                onToggleSite = { currentWebView()?.reload() },
                onOpenShieldSettings = {
                    AppDialogs.showShieldSettingsDialog(this, lifecycleScope)
                }
            )
        }

        // Bottom 8-Icon Toolbar
        binding.btnNavBack.setOnClickListener {
            val wv = currentWebView()
            if (wv != null && wv.canGoBack()) {
                wv.goBack()
            } else {
                showHomeForCurrentTab()
            }
        }
        binding.btnNavForward.setOnClickListener {
            currentWebView()?.takeIf { it.canGoForward() }?.goForward()
        }
        binding.btnNavHome.setOnClickListener { showHomeForCurrentTab() }
        binding.btnNavReader.setOnClickListener { openComicReader() }
        binding.btnNavNewTab.setOnClickListener { createNewTab(isIncognito = false) }
        binding.btnNavTranslate.setOnClickListener { openTranslateSheet() }
        binding.btnNavTabs.setOnClickListener {
            BottomSheets.showTabs(
                context = this,
                tabs = tabs,
                activeTabId = activeTabId,
                onSelectTab = { switchToTab(it) },
                onCloseTab = { closeTab(it) },
                onNewTab = { incog -> createNewTab(incog) }
            )
        }
        binding.btnNavMenu.setOnClickListener { openBrowserMenu() }

        // NTP Quick Actions
        binding.btnQuickBookmarks.setOnClickListener {
            AppDialogs.showBookmarksDialog(this) { navigateCurrentTab(it) }
        }
        binding.btnQuickHistory.setOnClickListener {
            AppDialogs.showHistoryDialog(this) { navigateCurrentTab(it) }
        }
        binding.btnQuickDownloads.setOnClickListener {
            AppDialogs.showDownloadsDialog(this) { navigateCurrentTab(it) }
        }
        binding.btnQuickIncognito.setOnClickListener {
            createNewTab(isIncognito = true)
        }
        binding.cardComicReader.setOnClickListener { openComicReader() }

        // Continue with this tab card
        binding.cardContinueTab.setOnClickListener {
            val last = prefs.getLastTab()
            if (last != null && last.url.isNotBlank()) navigateCurrentTab(last.url)
        }
        binding.btnContinueMore.setOnClickListener {
            AppDialogs.showHistoryDialog(this) { navigateCurrentTab(it) }
        }

        // Translation progress banner
        binding.btnBannerToggleOrig.setOnClickListener { toggleOriginalOnCurrentTab() }
        binding.btnBannerClose.setOnClickListener {
            binding.translationStatusBanner.visibility = View.GONE
            bridges[activeTabId]?.cancel()
        }

        // Auto-scroll stop
        binding.btnStopAutoScroll.setOnClickListener { toggleAutoScroll(false) }

        // Find-in-page controls
        binding.etFindQuery.setOnEditorActionListener { _, _, _ ->
            currentWebView()?.findAllAsync(binding.etFindQuery.text.toString())
            true
        }
        binding.btnFindNext.setOnClickListener { currentWebView()?.findNext(true) }
        binding.btnFindPrev.setOnClickListener { currentWebView()?.findNext(false) }
        binding.btnFindClose.setOnClickListener {
            binding.findBar.visibility = View.GONE
            currentWebView()?.clearMatches()
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.findBar.visibility == View.VISIBLE) {
                    binding.findBar.visibility = View.GONE
                    currentWebView()?.clearMatches()
                    return
                }
                val tab = currentTab()
                val wv = currentWebView()
                if (tab != null && tab.url.isNotBlank() && wv != null && wv.canGoBack()) {
                    wv.goBack()
                } else if (tab != null && tab.url.isNotBlank()) {
                    showHomeForCurrentTab()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun createNewTab(isIncognito: Boolean, initialUrl: String? = null) {
        val tab = BrowserTab(
            url = initialUrl ?: "",
            title = if (isIncognito) "تصفح متخفّ" else "علامة تبويب جديدة",
            isIncognito = isIncognito
        )
        tabs.add(tab)
        activeTabId = tab.id
        createWebViewForTab(tab)
        updateTabBadge()
        if (!initialUrl.isNullOrBlank()) {
            navigateCurrentTab(initialUrl)
        } else {
            showHomeForCurrentTab()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebViewForTab(tab: BrowserTab): WebView {
        val wv = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.chrome_bar_bg))
            settings.apply {
                javaScriptEnabled = true
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(true)
                domStorageEnabled = true
                databaseEnabled = !tab.isIncognito
                loadWithOverviewMode = true
                useWideViewPort = true
                builtInZoomControls = true
                displayZoomControls = false
                setSupportZoom(true)
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                cacheMode = if (tab.isIncognito) WebSettings.LOAD_NO_CACHE else WebSettings.LOAD_DEFAULT
                if (prefs.getBrowserSettings().desktopMode) {
                    userAgentString = DESKTOP_UA
                }
            }
            // Inject anti-popup + anti-popunder + cosmetic CSS shield BEFORE any page script runs!
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                runCatching {
                    WebViewCompat.addDocumentStartJavaScript(
                        this,
                        adBlocker.buildDocumentStartShieldJs(),
                        setOf("*")
                    )
                }
            }
            addJavascriptInterface(object {
                @JavascriptInterface
                fun onPopupBlocked(url: String) {
                    adBlocker.recordExternalBlock(url)
                    tab.blockedOnPage += 1
                    runOnUiThread {
                        if (tab.id == activeTabId) updateShieldBadge(tab.blockedOnPage)
                    }
                }
            }, "SMangaShield")

            CookieManager.getInstance().setAcceptCookie(!tab.isIncognito)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, !tab.isIncognito)
            setFindListener { active, count, _ ->
                binding.tvFindCount.text = if (count > 0) "${active + 1}/$count" else "0/0"
            }

            setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                handleDownload(url, userAgent, contentDisposition, mimeType)
            }

            webChromeClient = object : WebChromeClient() {
                /** Block ALL unauthorized popup / popunder windows triggered by manga ad scripts! */
                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean {
                    val pageHost = extractHost(tab.url)
                    if (!adBlocker.isEnabledForHost(pageHost)) return false
                    // Always block automatic/script popups and ad redirect windows
                    val transport = resultMsg?.obj as? WebView.WebViewTransport
                    val checker = WebView(this@MainActivity).apply {
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(v: WebView?, req: WebResourceRequest?): Boolean {
                                val target = req?.url?.toString() ?: return true
                                val tHost = extractHost(target)
                                val sameSite = !pageHost.isNullOrBlank() && !tHost.isNullOrBlank() &&
                                    (tHost == pageHost || tHost.endsWith(".$pageHost") || pageHost.endsWith(".$tHost"))
                                if (sameSite && isUserGesture && !adBlocker.isKnownAdDomain(target)) {
                                    navigateCurrentTab(target)
                                } else {
                                    adBlocker.recordExternalBlock(target)
                                    tab.blockedOnPage += 1
                                    if (tab.id == activeTabId) updateShieldBadge(tab.blockedOnPage)
                                }
                                v?.destroy()
                                return true
                            }
                        }
                    }
                    transport?.webView = checker
                    resultMsg?.sendToTarget()
                    adBlocker.recordExternalBlock("popup")
                    tab.blockedOnPage += 1
                    if (tab.id == activeTabId) updateShieldBadge(tab.blockedOnPage)
                    return true
                }

                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    if (tab.id != activeTabId) return
                    if (newProgress in 1..99 && tab.url.isNotBlank()) {
                        binding.webProgressBar.visibility = View.VISIBLE
                        binding.webProgressBar.progress = newProgress
                        binding.btnOmniboxAction.setImageResource(R.drawable.ic_close)
                        binding.btnOmniboxAction.visibility = View.VISIBLE
                    } else {
                        binding.webProgressBar.visibility = View.GONE
                        if (tab.url.isNotBlank()) {
                            binding.btnOmniboxAction.setImageResource(R.drawable.ic_reload)
                            binding.btnOmniboxAction.visibility = View.VISIBLE
                        }
                    }
                }

                override fun onReceivedTitle(view: WebView?, title: String?) {
                    if (!title.isNullOrBlank()) {
                        tab.title = title
                        if (!tab.isIncognito && tab.url.isNotBlank()) {
                            prefs.addHistory(title, tab.url)
                            prefs.saveLastTab(tab)
                        }
                    }
                }
            }

            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val reqUrl = request?.url?.toString() ?: return null
                    val pageHost = extractHost(tab.url)
                    if (adBlocker.shouldBlock(reqUrl, pageHost, request.isForMainFrame)) {
                        tab.blockedOnPage += 1
                        if (tab.id == activeTabId) {
                            runOnUiThread { updateShieldBadge(tab.blockedOnPage) }
                        }
                        return adBlocker.emptyBlockedResponse(reqUrl)
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val uri = request?.url ?: return false
                    val scheme = uri.scheme?.lowercase() ?: return false
                    val targetStr = uri.toString()
                    if (scheme != "http" && scheme != "https" && scheme != "about") {
                        adBlocker.recordExternalBlock(targetStr)
                        tab.blockedOnPage += 1
                        if (tab.id == activeTabId) updateShieldBadge(tab.blockedOnPage)
                        return true // Block intrusive intent://, market://, tg:// ad redirects
                    }
                    val pageHost = extractHost(tab.url)
                    if (adBlocker.isEnabledForHost(pageHost) && adBlocker.isKnownAdDomain(targetStr)) {
                        adBlocker.recordExternalBlock(targetStr)
                        tab.blockedOnPage += 1
                        if (tab.id == activeTabId) updateShieldBadge(tab.blockedOnPage)
                        return true
                    }
                    return false
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    if (url.isNullOrBlank() || url == "about:blank") return
                    tab.url = url
                    tab.blockedOnPage = 0
                    tab.isTranslated = false
                    tab.showOriginal = false
                    val host = extractHost(url)
                    if (view != null && adBlocker.isEnabledForHost(host)) {
                        view.evaluateJavascript(adBlocker.buildDocumentStartShieldJs(), null)
                    }
                    if (tab.id == activeTabId) {
                        updateOmniboxForTab(tab)
                        updateShieldBadge(0)
                    }
                }

                override fun onPageCommitVisible(view: WebView?, url: String?) {
                    val host = extractHost(url)
                    if (view != null && adBlocker.isEnabledForHost(host)) {
                        view.evaluateJavascript(adBlocker.buildShieldInjectionJs(host), null)
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    if (view == null || url.isNullOrBlank() || url == "about:blank") return
                    val host = extractHost(url)
                    val shieldJs = adBlocker.buildShieldInjectionJs(host)
                    if (shieldJs.isNotBlank()) view.evaluateJavascript(shieldJs, null)
                    adBlocker.flushStats()

                    if (!tab.isIncognito) {
                        tab.title = view.title ?: host ?: url
                        tab.lastUpdated = System.currentTimeMillis()
                        captureThumbnailAsync(view, tab)
                        prefs.saveLastTab(tab)
                        prefs.addHistory(tab.title, url)
                    }
                    if (tab.id == activeTabId) {
                        refreshNtpStats()
                        updateOmniboxForTab(tab)
                        updateShieldBadge(tab.blockedOnPage)
                    }
                }
            }
        }

        val bridge = WebPageTranslatorBridge(wv, pipeline, lifecycleScope) { done, total, msg ->
            runOnUiThread {
                if (tab.id != activeTabId) return@runOnUiThread
                binding.translationStatusBanner.visibility = View.VISIBLE
                binding.tvTranslationStatus.text = msg
                binding.pbTranslating.visibility = if (total > 0 && done < total) View.VISIBLE else View.GONE
            }
        }
        wv.addJavascriptInterface(object {
            @JavascriptInterface
            fun onPicked(selector: String) {
                runOnUiThread {
                    val host = extractHost(tab.url) ?: return@runOnUiThread
                    adBlocker.addCustomSelector(host, selector)
                    Toast.makeText(this@MainActivity, "تم حظر العنصر وحفظ القاعدة للموقع", Toast.LENGTH_SHORT).show()
                }
            }
        }, "SMangaPicker")

        webViews[tab.id] = wv
        bridges[tab.id] = bridge
        binding.webViewContainer.addView(wv)
        return wv
    }

    private fun switchToTab(tabId: String) {
        activeTabId = tabId
        webViews.forEach { (id, wv) ->
            wv.visibility = if (id == tabId) View.VISIBLE else View.GONE
        }
        val tab = currentTab() ?: return
        if (tab.url.isBlank()) {
            showHomeForCurrentTab()
        } else {
            binding.ntpScrollView.visibility = View.GONE
            binding.webViewContainer.visibility = View.VISIBLE
            updateOmniboxForTab(tab)
            updateShieldBadge(tab.blockedOnPage)
            updateTranslateIconTint(tab)
        }
        updateTabBadge()
    }

    private fun closeTab(tabId: String) {
        val wv = webViews.remove(tabId)
        bridges.remove(tabId)?.cancel()
        if (wv != null) {
            binding.webViewContainer.removeView(wv)
            wv.destroy()
        }
        tabs.removeAll { it.id == tabId }
        if (tabs.isEmpty()) {
            createNewTab(isIncognito = false)
        } else {
            switchToTab(tabs.last().id)
        }
    }

    private fun showHomeForCurrentTab() {
        val tab = currentTab() ?: return
        tab.url = ""
        tab.blockedOnPage = 0
        binding.webViewContainer.visibility = View.GONE
        binding.ntpScrollView.visibility = View.VISIBLE
        binding.translationStatusBanner.visibility = View.GONE
        binding.webProgressBar.visibility = View.GONE
        binding.btnOmniboxAction.visibility = View.GONE
        binding.etOmnibox.setText("")
        binding.ivOmniboxLeading.setImageResource(R.drawable.ic_google_g)
        binding.tvIncognitoBadge.visibility = if (tab.isIncognito) View.VISIBLE else View.GONE
        updateShieldBadge(0)
        refreshNtpStats()
        refreshContinueCard()
        renderShortcuts()
        updateTranslateIconTint(tab)
    }

    private fun navigateCurrentTab(url: String) {
        val tab = currentTab() ?: return
        val wv = webViews[tab.id] ?: createWebViewForTab(tab)
        tab.url = url
        binding.ntpScrollView.visibility = View.GONE
        binding.webViewContainer.visibility = View.VISIBLE
        webViews.forEach { (id, v) -> v.visibility = if (id == tab.id) View.VISIBLE else View.GONE }
        updateOmniboxForTab(tab)
        wv.loadUrl(url)
    }

    private fun updateOmniboxForTab(tab: BrowserTab) {
        if (tab.url.isBlank()) {
            binding.etOmnibox.setText("")
            binding.ivOmniboxLeading.setImageResource(R.drawable.ic_google_g)
            binding.btnOmniboxAction.visibility = View.GONE
        } else {
            val pretty = tab.url.removePrefix("https://").removePrefix("http://").removePrefix("www.")
            binding.etOmnibox.setText(pretty)
            binding.ivOmniboxLeading.setImageResource(R.drawable.ic_settings)
            binding.btnOmniboxAction.visibility = View.VISIBLE
        }
        val barColor = if (tab.isIncognito) R.color.incognito_bar_bg else R.color.chrome_bar_bg
        binding.omniboxRow.setBackgroundColor(ContextCompat.getColor(this, barColor))
        binding.bottomToolbar.setBackgroundColor(ContextCompat.getColor(this, barColor))
    }

    private fun updateShieldBadge(count: Int) {
        if (count > 0) {
            binding.tvShieldBadge.visibility = View.VISIBLE
            binding.tvShieldBadge.text = if (count > 99) "99" else count.toString()
        } else {
            binding.tvShieldBadge.visibility = View.GONE
        }
    }

    private fun updateTranslateIconTint(tab: BrowserTab) {
        val col = if (tab.isTranslated && !tab.showOriginal) R.color.accent_blue else R.color.text_primary
        binding.btnNavTranslate.setColorFilter(ContextCompat.getColor(this, col))
    }

    private fun updateTabBadge() {
        binding.tvTabCount.text = tabs.size.toString()
    }

    private fun refreshNtpStats() {
        val s = adBlocker.getSettings()
        binding.tvStatBlocked.text = s.totalBlocked.toString()
        val mb = s.estimatedBytesSaved / (1024.0 * 1024.0)
        binding.tvStatData.text = String.format(Locale.US, "%.1f ميغابايت", mb)
        val sec = s.estimatedTimeSavedMs / 1000.0
        binding.tvStatTime.text = String.format(Locale.US, "%.1f ث", sec)
    }

    private fun refreshContinueCard() {
        val last = prefs.getLastTab()
        if (last == null || last.url.isBlank()) {
            binding.cardContinueTab.visibility = View.GONE
            return
        }
        binding.cardContinueTab.visibility = View.VISIBLE
        binding.tvContinueTitle.text = last.title.ifBlank { last.url }
        binding.tvContinueDomain.text = extractHost(last.url) ?: last.url
        if (!last.thumbnailBase64.isNullOrBlank()) {
            runCatching {
                val bytes = Base64.decode(last.thumbnailBase64, Base64.DEFAULT)
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (bmp != null) binding.ivContinueThumb.setImageBitmap(bmp)
            }
        }
    }

    private fun renderShortcuts() {
        binding.shortcutsContainer.removeAllViews()
        val dp = resources.displayMetrics.density
        val list = prefs.getShortcuts()

        for (sc in list) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams((76 * dp).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = (12 * dp).toInt()
                }
                setOnClickListener { navigateCurrentTab(sc.url) }
                setOnLongClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("حذف الاختصار")
                        .setMessage("هل تريد حذف ${sc.title}؟")
                        .setPositiveButton("حذف") { _, _ ->
                            val updated = prefs.getShortcuts().filter { it.id != sc.id }
                            prefs.saveShortcuts(updated)
                            renderShortcuts()
                        }
                        .setNegativeButton("إلغاء", null)
                        .show()
                    true
                }
            }
            val circle = TextView(this).apply {
                text = sc.title.take(1).uppercase()
                textSize = 20f
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                layoutParams = LinearLayout.LayoutParams((54 * dp).toInt(), (54 * dp).toInt())
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(sc.iconColor)
                }
            }
            val tv = TextView(this).apply {
                text = sc.title
                textSize = 11.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                setPadding(0, (6 * dp).toInt(), 0, 0)
            }
            item.addView(circle)
            item.addView(tv)
            binding.shortcutsContainer.addView(item)
        }

        // "+ اختصار جديد" button matching Screenshot 2
        val addItem = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams((76 * dp).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
            setOnClickListener {
                AppDialogs.showAddShortcutDialog(this@MainActivity) { renderShortcuts() }
            }
        }
        val addCircle = ImageView(this).apply {
            setImageResource(R.drawable.ic_add)
            setColorFilter(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            setPadding((14 * dp).toInt(), (14 * dp).toInt(), (14 * dp).toInt(), (14 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams((54 * dp).toInt(), (54 * dp).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ContextCompat.getColor(this@MainActivity, R.color.ntp_shortcut_circle))
            }
        }
        val addTv = TextView(this).apply {
            text = getString(R.string.new_shortcut)
            textSize = 11.5f
            maxLines = 1
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            setPadding(0, (6 * dp).toInt(), 0, 0)
        }
        addItem.addView(addCircle)
        addItem.addView(addTv)
        binding.shortcutsContainer.addView(addItem)
    }

    private fun openTranslateSheet() {
        val tab = currentTab() ?: return
        if (tab.url.isBlank()) {
            Toast.makeText(this, "افتح فصل مانغا أو صفحة أولاً ثم اضغط ترجمة", Toast.LENGTH_SHORT).show()
            return
        }
        BottomSheets.showTranslate(
            context = this,
            isCurrentlyShowingOriginal = tab.showOriginal,
            onRetranslate = { settings -> runTranslationOnCurrentTab(settings, force = true) },
            onToggleOriginal = { orig ->
                tab.showOriginal = orig
                bridges[tab.id]?.toggleOriginal(orig)
                binding.btnBannerToggleOrig.text = if (orig) "الترجمة" else "الأصل"
                updateTranslateIconTint(tab)
            },
            onOpenAiKeys = { AppDialogs.showAiKeysAndOcrDialog(this) {} },
            onExportNanoBanana = { exportNanoBananaFromCurrentTab() },
            onImportNanoBanana = { pickReturnedSheetLauncher.launch("image/*") }
        )
    }

    private fun exportNanoBananaFromCurrentTab() {
        val tab = currentTab() ?: return
        val bridge = bridges[tab.id] ?: return
        binding.translationStatusBanner.visibility = View.VISIBLE
        binding.pbTranslating.visibility = View.VISIBLE
        binding.tvTranslationStatus.text = "جاري اكتشاف الفقاعات وتجهيز شبكة Nano Banana..."

        bridge.discoverComicImages { list, pageUrl, cookies, ua ->
            if (list.isEmpty()) {
                binding.pbTranslating.visibility = View.GONE
                binding.tvTranslationStatus.text = "لم يتم العثور على صور فصول"
                return@discoverComicImages
            }
            lifecycleScope.launch {
                val pairs = mutableListOf<Pair<String, Bitmap>>()
                val rectsMap = mutableMapOf<String, List<android.graphics.Rect>>()
                nbOriginalBitmaps.clear()

                // Download up to 4 nearest visible chapter images to gather up to 9 sharp bubbles
                for (item in list.take(4)) {
                    val bmp = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        pipeline.downloadBitmapPublic(item.url, pageUrl, cookies, ua)
                    } ?: continue
                    val boxes = nanoBanana.detectBubbleBoxesOpenCv(bmp)
                    if (boxes.isNotEmpty()) {
                        nbOriginalBitmaps[item.url] = bmp
                        pairs.add(item.url to bmp)
                        rectsMap[item.url] = boxes
                    }
                    if (rectsMap.values.sumOf { it.size } >= 9) break
                }

                if (pairs.isEmpty()) {
                    binding.pbTranslating.visibility = View.GONE
                    binding.tvTranslationStatus.text = "لم يتم اكتشاف فقاعات قابلة للقص في الصور القريبة"
                    return@launch
                }

                val exported = nanoBanana.exportContactSheetForGeminiApp(
                    context = this@MainActivity,
                    items = pairs,
                    bubblesByKey = rectsMap,
                    maxBubbles = 9
                )
                binding.pbTranslating.visibility = View.GONE
                if (exported != null) {
                    val (session, uri) = exported
                    binding.tvTranslationStatus.text = "تم تجهيز ${session.slots.size} فقاعة وإرسالها لـ Gemini (Nano Banana)"
                    nanoBanana.shareSheetToGeminiApp(this@MainActivity, uri, session.slots.size)
                } else {
                    binding.tvTranslationStatus.text = "تعذر حفظ شبكة الفقاعات"
                }
            }
        }
    }

    private fun importNanoBananaReturnedSheet(uri: Uri) {
        val tab = currentTab() ?: return
        val bridge = bridges[tab.id] ?: return
        val session = nanoBanana.loadLastSession(this)
        if (session == null) {
            Toast.makeText(this, "صدّر شبكة الفقاعات أولاً ثم استورد الصورة المترجمة", Toast.LENGTH_LONG).show()
            return
        }
        binding.translationStatusBanner.visibility = View.VISIBLE
        binding.pbTranslating.visibility = View.VISIBLE
        binding.tvTranslationStatus.text = "جاري إعادة كل فقاعة مترجمة إلى مكانها بدقة..."

        lifecycleScope.launch {
            val returned = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                }.getOrNull()
            }
            if (returned == null) {
                binding.pbTranslating.visibility = View.GONE
                binding.tvTranslationStatus.text = "تعذر قراءة الصورة المختارة"
                return@launch
            }
            // Reload missing originals if process restarted
            if (nbOriginalBitmaps.isEmpty()) {
                val pageUrl = webViews[tab.id]?.url ?: ""
                val cookies = runCatching { CookieManager.getInstance().getCookie(pageUrl) }.getOrNull()
                val ua = webViews[tab.id]?.settings?.userAgentString
                session.slots.map { it.sourceKey }.distinct().forEach { url ->
                    val bmp = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        pipeline.downloadBitmapPublic(url, pageUrl, cookies, ua)
                    }
                    if (bmp != null) nbOriginalBitmaps[url] = bmp
                }
            }

            val updated = nanoBanana.reapplyReturnedSheet(this@MainActivity, returned, session, nbOriginalBitmaps)
            returned.recycle()

            for ((origUrl, newBmp) in updated) {
                val baos = ByteArrayOutputStream()
                newBmp.compress(Bitmap.CompressFormat.JPEG, 96, baos)
                val dataUrl = "data:image/jpeg;base64,${Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)}"
                bridge.swapImageByOrigUrl(origUrl, dataUrl)
            }
            tab.isTranslated = true
            tab.showOriginal = false
            updateTranslateIconTint(tab)
            binding.pbTranslating.visibility = View.GONE
            binding.tvTranslationStatus.text = "تمت إعادة ${session.slots.size} فقاعة مترجمة من Nano Banana بنجاح!"
        }
    }

    private fun runTranslationOnCurrentTab(settings: TranslationSettings, force: Boolean) {
        val tab = currentTab() ?: return
        val bridge = bridges[tab.id] ?: return
        tab.isTranslated = true
        tab.showOriginal = false
        updateTranslateIconTint(tab)
        binding.translationStatusBanner.visibility = View.VISIBLE
        binding.pbTranslating.visibility = View.VISIBLE
        binding.tvTranslationStatus.text = "جاري فحص الصور واكتشاف النص..."
        binding.btnBannerToggleOrig.text = "الأصل"
        if (settings.translateImages) {
            bridge.startTranslation(settings, force)
        } else {
            bridge.translatePageTextNodes(settings)
            binding.tvTranslationStatus.text = "تمت ترجمة نصوص الصفحة"
            binding.pbTranslating.visibility = View.GONE
        }
    }

    private fun toggleOriginalOnCurrentTab() {
        val tab = currentTab() ?: return
        tab.showOriginal = !tab.showOriginal
        bridges[tab.id]?.toggleOriginal(tab.showOriginal)
        binding.btnBannerToggleOrig.text = if (tab.showOriginal) "الترجمة" else "الأصل"
        updateTranslateIconTint(tab)
    }

    private fun openBrowserMenu() {
        val tab = currentTab() ?: return
        val wv = currentWebView()
        val isBookmarked = prefs.getBookmarks().any { it.url == tab.url && tab.url.isNotBlank() }

        BottomSheets.showMenu(
            context = this,
            canGoBack = wv?.canGoBack() == true,
            isBookmarked = isBookmarked,
            isDesktop = prefs.getBrowserSettings().desktopMode,
            isIncognito = tab.isIncognito,
            isAutoScroll = autoScrollRunning,
            onBack = { wv?.goBack() },
            onReload = { wv?.reload() },
            onToggleBookmark = { toggleBookmark(tab) },
            onDesktopToggle = { toggleDesktopMode() },
            onReaderMode = { applyReadingMode() },
            onExtensionsInfo = { AppDialogs.showAiKeysAndOcrDialog(this) {} },
            onShare = { shareCurrentPage(tab) },
            onTranslate = { openTranslateSheet() },
            onFindInPage = {
                binding.findBar.visibility = View.VISIBLE
                binding.etFindQuery.requestFocus()
            },
            onBlockElement = { startElementPicker() },
            onAssistant = { AppDialogs.showAiKeysAndOcrDialog(this) {} },
            onSaveOffline = { savePageOffline(tab) },
            onIncognitoTab = { createNewTab(isIncognito = true) },
            onNewTab = { createNewTab(isIncognito = false) },
            onAutoScroll = { toggleAutoScroll(!autoScrollRunning) },
            onAddToHome = { pinSiteToHomeScreen(tab) },
            onOpenBookmarks = { AppDialogs.showBookmarksDialog(this) { navigateCurrentTab(it) } },
            onOpenHistory = { AppDialogs.showHistoryDialog(this) { navigateCurrentTab(it) } },
            onOpenDownloads = { AppDialogs.showDownloadsDialog(this) { navigateCurrentTab(it) } },
            onOpenReader = { openComicReader() },
            onClearData = { clearBrowsingData() },
            onOpenSettings = {
                AppDialogs.showBrowserSettingsDialog(this) {
                    AppDialogs.showAiKeysAndOcrDialog(this) {}
                }
            }
        )
    }

    private fun toggleBookmark(tab: BrowserTab) {
        if (tab.url.isBlank()) return
        val list = prefs.getBookmarks()
        if (list.any { it.url == tab.url }) {
            list.removeAll { it.url == tab.url }
            Toast.makeText(this, "تمت إزالة الإشارة المرجعية", Toast.LENGTH_SHORT).show()
        } else {
            list.add(0, BookmarkItem(title = tab.title.ifBlank { tab.url }, url = tab.url))
            Toast.makeText(this, "تمت إضافة الإشارة المرجعية", Toast.LENGTH_SHORT).show()
        }
        prefs.saveBookmarks(list)
    }

    private fun toggleDesktopMode() {
        val bs = prefs.getBrowserSettings()
        bs.desktopMode = !bs.desktopMode
        prefs.saveBrowserSettings(bs)
        currentWebView()?.let { wv ->
            wv.settings.userAgentString = if (bs.desktopMode) DESKTOP_UA else null
            wv.reload()
        }
        Toast.makeText(this, if (bs.desktopMode) "تم تفعيل وضع سطح المكتب" else "تم تفعيل وضع الجوال", Toast.LENGTH_SHORT).show()
    }

    private fun applyReadingMode() {
        val js = """
            (function(){
              document.querySelectorAll('header,footer,nav,aside,.sidebar,.comments,#comments').forEach(e=>e.style.display='none');
              document.body.style.background='#0e0e11';
              document.body.style.color='#f0f2f5';
            })();
        """.trimIndent()
        currentWebView()?.evaluateJavascript(js, null)
        Toast.makeText(this, "تم تفعيل وضع القراءة النظيف", Toast.LENGTH_SHORT).show()
    }

    private fun startElementPicker() {
        val js = """
            (function(){
              alert('اضغط على أي عنصر مزعج أو إعلان لإخفائه نهائياً في هذا الموقع');
              function handler(e){
                e.preventDefault(); e.stopPropagation();
                document.removeEventListener('click', handler, true);
                const el = e.target;
                el.style.display = 'none';
                let sel = el.tagName.toLowerCase();
                if (el.id) sel = '#' + el.id;
                else if (el.className && typeof el.className === 'string') {
                  const cls = el.className.trim().split(/\s+/)[0];
                  if (cls) sel += '.' + cls;
                }
                if (window.SMangaPicker) window.SMangaPicker.onPicked(sel);
              }
              document.addEventListener('click', handler, true);
            })();
        """.trimIndent()
        currentWebView()?.evaluateJavascript(js, null)
    }

    private fun savePageOffline(tab: BrowserTab) {
        val wv = currentWebView() ?: return
        if (tab.url.isBlank()) return
        val dir = File(filesDir, "offline").apply { mkdirs() }
        val file = File(dir, "page_${System.currentTimeMillis()}.mht")
        wv.saveWebArchive(file.absolutePath, false) { path ->
            if (!path.isNullOrBlank()) {
                prefs.addDownload(DownloadRecord(title = tab.title, url = tab.url, localPath = path))
                Toast.makeText(this, "تم حفظ الصفحة للقراءة بلا إنترنت", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun pinSiteToHomeScreen(tab: BrowserTab) {
        if (tab.url.isBlank()) return
        val intent = Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = Uri.parse(tab.url)
        }
        val shortcut = ShortcutInfoCompat.Builder(this, "sc_${tab.url.hashCode()}")
            .setShortLabel(tab.title.take(18).ifBlank { "SManga" })
            .setLongLabel(tab.title.ifBlank { tab.url })
            .setIcon(IconCompat.createWithResource(this, R.mipmap.ic_launcher))
            .setIntent(intent)
            .build()
        ShortcutManagerCompat.requestPinShortcut(this, shortcut, null)
    }

    private fun shareCurrentPage(tab: BrowserTab) {
        if (tab.url.isBlank()) return
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, tab.title)
            putExtra(Intent.EXTRA_TEXT, tab.url)
        }
        startActivity(Intent.createChooser(send, "مشاركة الصفحة"))
    }

    private fun handleDownload(url: String, ua: String?, disposition: String?, mime: String?) {
        runCatching {
            val fileName = URLUtil.guessFileName(url, disposition, mime)
            val req = DownloadManager.Request(Uri.parse(url)).apply {
                setMimeType(mime)
                addRequestHeader("User-Agent", ua ?: "")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
            }
            val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
            dm.enqueue(req)
            prefs.addDownload(DownloadRecord(title = fileName, url = url, localPath = "Downloads/$fileName"))
            Toast.makeText(this, "بدأ تنزيل $fileName", Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(this, "تعذر بدء التنزيل", Toast.LENGTH_SHORT).show()
        }
    }

    private fun clearBrowsingData() {
        AlertDialog.Builder(this)
            .setTitle("حذف بيانات التصفح")
            .setMessage("هل تريد مسح السجل وملفات الارتباط وذاكرة التخزين المؤقت؟")
            .setPositiveButton("حذف") { _, _ ->
                prefs.clearHistory()
                CookieManager.getInstance().removeAllCookies(null)
                WebStorage.getInstance().deleteAllData()
                currentWebView()?.clearCache(true)
                pipeline.clearCache()
                Toast.makeText(this, "تم حذف بيانات التصفح", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun toggleAutoScroll(enable: Boolean) {
        autoScrollRunning = enable
        binding.autoScrollPill.visibility = if (enable) View.VISIBLE else View.GONE
        if (enable) autoScrollHandler.post(autoScrollRunnable)
        else autoScrollHandler.removeCallbacks(autoScrollRunnable)
    }

    private fun openComicReader() {
        startActivity(Intent(this, ComicReaderActivity::class.java))
    }

    private fun captureThumbnailAsync(webView: WebView, tab: BrowserTab) {
        runCatching {
            val w = webView.width.coerceAtLeast(1)
            val h = (w * 0.75f).toInt().coerceAtMost(webView.height.coerceAtLeast(1))
            if (w <= 0 || h <= 0) return
            val bmp = Bitmap.createBitmap(240, 240, Bitmap.Config.RGB_565)
            val c = android.graphics.Canvas(bmp)
            val scale = 240f / w.toFloat()
            c.scale(scale, scale)
            webView.draw(c)
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 70, baos)
            tab.thumbnailBase64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            bmp.recycle()
        }
    }

    private fun resolveInputToUrl(raw: String): String {
        val t = raw.trim()
        return when {
            t.startsWith("http://") || t.startsWith("https://") -> t
            t.contains(".") && !t.contains(" ") -> "https://$t"
            else -> prefs.getBrowserSettings().searchEngineUrl + URLEncoder.encode(t, "UTF-8")
        }
    }

    private fun extractHost(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return runCatching { Uri.parse(url).host?.lowercase()?.removePrefix("www.") }.getOrNull()
    }

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(binding.etOmnibox.windowToken, 0)
    }

    private fun currentTab(): BrowserTab? = tabs.find { it.id == activeTabId }
    private fun currentWebView(): WebView? = webViews[activeTabId]

    override fun onDestroy() {
        autoScrollHandler.removeCallbacks(autoScrollRunnable)
        adBlocker.flushStats()
        webViews.values.forEach { it.destroy() }
        super.onDestroy()
    }

    companion object {
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    }
}
