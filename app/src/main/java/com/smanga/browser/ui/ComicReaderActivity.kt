package com.smanga.browser.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.smanga.browser.SMangaApp
import com.smanga.browser.databinding.ActivityComicReaderBinding
import com.smanga.browser.model.TranslationSettings
import com.smanga.browser.translation.MangaPagePipeline
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

/**
 * Full Comic/Manga Reader ("قارئ القصص المصورة"):
 *  - Opens local chapter images or CBZ/ZIP comic archives
 *  - Connects to Komga self-hosted comic servers (opens web UI cleanly in SManga browser or reader)
 *  - Runs the REAL SManga OCR + OpenCV Gradient Inpainting + Arabic RTL translation pipeline on every page!
 */
class ComicReaderActivity : AppCompatActivity() {

    private lateinit var binding: ActivityComicReaderBinding
    private val pipeline = MangaPagePipeline()
    private val nanoBanana = com.smanga.browser.translation.NanoBananaBridge()
    private val pages = mutableListOf<PageItem>()
    private lateinit var adapter: PageAdapter
    private var showOriginal = false

    private val pickNbReturnedLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) importNbToReader(uri)
    }

    private val pickImagesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) loadImageUris(uris)
    }

    private val pickCbzLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) loadCbzArchive(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityComicReaderBinding.inflate(layoutInflater)
        setContentView(binding.root)

        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, windowInsets ->
            val bars = windowInsets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            windowInsets
        }

        adapter = PageAdapter(pages)
        binding.rvReaderPages.layoutManager = LinearLayoutManager(this)
        binding.rvReaderPages.adapter = adapter

        binding.btnReaderBack.setOnClickListener { finish() }
        binding.btnOpenImages.setOnClickListener {
            pickImagesLauncher.launch(arrayOf("image/*"))
        }
        binding.btnOpenCbz.setOnClickListener {
            pickCbzLauncher.launch(arrayOf("application/zip", "application/x-cbz", "*/*"))
        }
        binding.btnReaderOpen.setOnClickListener {
            val opts = arrayOf("اختيار صور الفصل", "فتح ملف CBZ / ZIP", "الاتصال بخادم Komga")
            AlertDialog.Builder(this)
                .setTitle("فتح قصة مصورة")
                .setItems(opts) { _, i ->
                    when (i) {
                        0 -> pickImagesLauncher.launch(arrayOf("image/*"))
                        1 -> pickCbzLauncher.launch(arrayOf("application/zip", "application/x-cbz", "*/*"))
                        2 -> promptKomgaServer()
                    }
                }.show()
        }
        binding.btnConnectKomga.setOnClickListener { promptKomgaServer() }

        binding.btnReaderTranslate.setOnClickListener {
            if (pages.isEmpty()) {
                Toast.makeText(this, "افتح فصلاً أو صوراً أولاً", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            BottomSheets.showTranslate(
                context = this,
                isCurrentlyShowingOriginal = showOriginal,
                onRetranslate = { settings -> translateAllPages(settings) },
                onToggleOriginal = { orig ->
                    showOriginal = orig
                    adapter.notifyDataSetChanged()
                },
                onOpenAiKeys = { AppDialogs.showAiKeysAndOcrDialog(this) {} },
                onExportNanoBanana = { exportNbFromReader() },
                onImportNanoBanana = { pickNbReturnedLauncher.launch("image/*") }
            )
        }
    }

    private fun exportNbFromReader() {
        binding.tvReaderStatus.text = "جاري تجهيز شبكة فقاعات Nano Banana..."
        lifecycleScope.launch {
            val items = pages.take(6).mapIndexed { idx, p -> idx.toString() to p.original }
            val exported = nanoBanana.exportContactSheetForGeminiApp(this@ComicReaderActivity, items, emptyMap(), maxBubbles = 9)
            if (exported != null) {
                val (session, uri) = exported
                binding.tvReaderStatus.text = "تم تجهيز ${session.slots.size} فقاعة وإرسالها لـ Gemini"
                nanoBanana.shareSheetToGeminiApp(this@ComicReaderActivity, uri, session.slots.size)
            } else {
                binding.tvReaderStatus.text = "لم يتم العثور على فقاعات في الصفحات المفتوحة"
            }
        }
    }

    private fun importNbToReader(uri: Uri) {
        val session = nanoBanana.loadLastSession(this) ?: run {
            Toast.makeText(this, "صدّر الشبكة أولاً", Toast.LENGTH_SHORT).show()
            return
        }
        binding.tvReaderStatus.text = "جاري إعادة الفقاعات المترجمة إلى مكانها..."
        lifecycleScope.launch {
            val ret = withContext(Dispatchers.IO) {
                runCatching { contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } }.getOrNull()
            } ?: return@launch
            val origMap = pages.mapIndexed { idx, p -> idx.toString() to p.original }.toMap()
            val updated = nanoBanana.reapplyReturnedSheet(this@ComicReaderActivity, ret, session, origMap)
            ret.recycle()
            updated.forEach { (k, bmp) ->
                k.toIntOrNull()?.let { idx ->
                    if (idx in pages.indices) {
                        pages[idx].translated = bmp
                        adapter.notifyItemChanged(idx)
                    }
                }
            }
            showOriginal = false
            binding.tvReaderStatus.text = "تمت إعادة ${session.slots.size} فقاعة من Nano Banana!"
        }
    }

    private fun loadImageUris(uris: List<Uri>) {
        binding.tvReaderStatus.text = "جاري تحميل ${uris.size} صفحة..."
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                uris.mapNotNull { uri ->
                    runCatching {
                        contentResolver.openInputStream(uri)?.use { stream ->
                            val bytes = stream.readBytes()
                            decodeSafe(bytes)?.let { PageItem(it) }
                        }
                    }.getOrNull()
                }
            }
            showLoadedPages(loaded, "صور محلية (${loaded.size} صفحة)")
        }
    }

    private fun loadCbzArchive(uri: Uri) {
        binding.tvReaderStatus.text = "جاري فك ضغط ملف CBZ / ZIP..."
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val entries = mutableListOf<Pair<String, ByteArray>>()
                runCatching {
                    contentResolver.openInputStream(uri)?.use { fis ->
                        ZipInputStream(fis).use { zis ->
                            var entry = zis.nextEntry
                            while (entry != null) {
                                val n = entry.name.lowercase()
                                if (!entry.isDirectory && (n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png") || n.endsWith(".webp"))) {
                                    val baos = ByteArrayOutputStream()
                                    zis.copyTo(baos)
                                    entries.add(entry.name to baos.toByteArray())
                                }
                                entry = zis.nextEntry
                            }
                        }
                    }
                }
                entries.sortBy { it.first }
                entries.take(120).mapNotNull { (_, bytes) -> decodeSafe(bytes)?.let { PageItem(it) } }
            }
            if (loaded.isEmpty()) {
                binding.tvReaderStatus.text = "لم يتم العثور على صور داخل الملف"
            } else {
                showLoadedPages(loaded, "ملف CBZ (${loaded.size} صفحة)")
            }
        }
    }

    private fun showLoadedPages(loaded: List<PageItem>, title: String) {
        pages.clear()
        pages.addAll(loaded)
        showOriginal = false
        binding.tvReaderTitle.text = title
        binding.readerEmptyState.visibility = if (pages.isEmpty()) View.VISIBLE else View.GONE
        binding.rvReaderPages.visibility = if (pages.isEmpty()) View.GONE else View.VISIBLE
        binding.tvReaderStatus.text = "اضغط زر الترجمة (文A) لترجمة الفصل بالترميم الفعلي"
        adapter.notifyDataSetChanged()
    }

    private fun translateAllPages(settings: TranslationSettings) {
        showOriginal = false
        pipeline.clearCache()
        lifecycleScope.launch {
            for (i in pages.indices) {
                binding.tvReaderStatus.text = "جاري ترجمة الصفحة ${i + 1}/${pages.size} (اكتشاف النص + ترميم OpenCV)..."
                val res = pipeline.translateBitmap(pages[i].original, settings)
                pages[i].translated = res.translatedBitmap
                adapter.notifyItemChanged(i)
                binding.tvReaderStatus.text =
                    "صفحة ${i + 1}/${pages.size}: ${res.bubblesFound} فقاعة (ترميم فعلي للمتدرج: ${res.inpaintedGradientCount})"
            }
            binding.tvReaderStatus.text = "اكتملت ترجمة جميع الصفحات (${pages.size})!"
        }
    }

    private fun promptKomgaServer() {
        val prefs = SMangaApp.instance.prefs
        val bs = prefs.getBrowserSettings()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
        }
        val et = EditText(this).apply {
            hint = "http://192.168.1.10:25600"
            setText(bs.komgaServerUrl)
        }
        box.addView(et)
        AlertDialog.Builder(this)
            .setTitle("الاتصال بخادم Komga")
            .setMessage("سيتم فتح واجهة Komga داخل متصفح SManga مع دعم ترجمة الفصول مباشرة.")
            .setView(box)
            .setPositiveButton("فتح") { _, _ ->
                var url = et.text.toString().trim()
                if (url.isNotBlank()) {
                    if (!url.startsWith("http://") && !url.startsWith("https://")) url = "http://$url"
                    bs.komgaServerUrl = url
                    prefs.saveBrowserSettings(bs)
                    val intent = Intent(this, MainActivity::class.java).apply {
                        action = Intent.ACTION_VIEW
                        data = Uri.parse(url)
                    }
                    startActivity(intent)
                    finish()
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun decodeSafe(bytes: ByteArray): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        var sample = 1
        while (opts.outWidth / sample > 2000) sample *= 2
        return BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        )
    }

    data class PageItem(
        val original: Bitmap,
        var translated: Bitmap? = null
    )

    inner class PageAdapter(private val items: List<PageItem>) :
        RecyclerView.Adapter<PageAdapter.VH>() {

        inner class VH(val iv: ImageView) : RecyclerView.ViewHolder(iv)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val iv = ImageView(parent.context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                adjustViewBounds = true
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            return VH(iv)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val p = items[position]
            holder.iv.setImageBitmap(if (showOriginal) p.original else (p.translated ?: p.original))
        }

        override fun getItemCount(): Int = items.size
    }
}
