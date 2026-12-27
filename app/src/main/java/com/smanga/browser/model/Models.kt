package com.smanga.browser.model

import java.util.UUID

data class BrowserTab(
    val id: String = UUID.randomUUID().toString(),
    var url: String = "",
    var title: String = "علامة تبويب جديدة",
    var isIncognito: Boolean = false,
    var isTranslated: Boolean = false,
    var showOriginal: Boolean = false,
    var blockedOnPage: Int = 0,
    var thumbnailBase64: String? = null,
    var lastUpdated: Long = System.currentTimeMillis()
)

data class BookmarkItem(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val url: String,
    val addedAt: Long = System.currentTimeMillis()
)

data class HistoryItem(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val url: String,
    val visitedAt: Long = System.currentTimeMillis()
)

data class ShortcutItem(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val url: String,
    val iconColor: Int = 0xFF3E3852.toInt()
)

data class DownloadRecord(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val url: String,
    val localPath: String,
    val createdAt: Long = System.currentTimeMillis()
)

enum class TranslationEngineMode(val labelAr: String) {
    ONLINE("عبر الإنترنت"),
    ON_DEVICE("على الجهاز"),
    AI_KEY("مفتاح الذكاء الاصطناعي")
}

enum class AiProvider(
    val id: String,
    val displayName: String,
    val defaultModel: String,
    val baseUrl: String,
    val supportsVision: Boolean
) {
    GEMINI(
        "gemini",
        "Google (Gemini)",
        "gemini-2.5-flash",
        "https://generativelanguage.googleapis.com/v1beta/models",
        true
    ),
    OPENAI(
        "openai",
        "OpenAI (GPT-4o)",
        "gpt-4o-mini",
        "https://api.openai.com/v1/chat/completions",
        true
    ),
    OPENROUTER(
        "openrouter",
        "OpenRouter",
        "google/gemini-2.0-flash-001",
        "https://openrouter.ai/api/v1/chat/completions",
        true
    ),
    GROQ(
        "groq",
        "Groq (Llama)",
        "meta-llama/llama-4-scout-17b-16e-instruct",
        "https://api.groq.com/openai/v1/chat/completions",
        true
    ),
    DEEPSEEK(
        "deepseek",
        "DeepSeek",
        "deepseek-chat",
        "https://api.deepseek.com/v1/chat/completions",
        false
    ),
    CUSTOM(
        "custom",
        "مزوّد مخصص (OpenAI API)",
        "gpt-4o-mini",
        "",
        true
    )
}

data class AiKeyEntry(
    val id: String = UUID.randomUUID().toString(),
    var key: String,
    var label: String = "",
    var providerId: String = AiProvider.GEMINI.id,
    var exhaustedUntil: Long = 0L,
    var failCount: Int = 0,
    var successCount: Int = 0
)

enum class TranslationFont(val id: String, val labelAr: String) {
    DEFAULT_BOLD("default_bold", "الافتراضي (عريض)"),
    DEFAULT_REGULAR("default_regular", "الافتراضي (عادي)"),
    SERIF("serif", "نسخ / كلاسيكي"),
    CONDENSED("condensed", "مضغوط للمانغا")
}

enum class TranslationColorMode(val id: String, val labelAr: String) {
    ORIGINAL("original", "الأصلي"),
    AUTO_CONTRAST("auto", "تلقائي حسب الخلفية"),
    BLACK("black", "أسود"),
    WHITE("white", "أبيض")
}

enum class TextCasingMode(val id: String, val label: String) {
    ORIGINAL("original", "الأصلية"),
    UPPER("upper", "ABC"),
    LOWER("lower", "abc"),
    TITLE("title", "Abc")
}

data class TranslationSettings(
    var sourceLang: String = "auto",
    var targetLang: String = "ar",
    var engineMode: TranslationEngineMode = TranslationEngineMode.ONLINE,
    var aiProviderId: String = AiProvider.GEMINI.id,
    var aiModelOverride: String = "",
    var customBaseUrl: String = "",
    var cloudVisionApiKey: String = "",
    var useCloudVisionForHighQuality: Boolean = true,
    var translateImages: Boolean = true,
    /** 0 = Fast (الأسرع), 1 = Balanced (متوازنة), 2 = High Quality (الدقة القصوى) */
    var ocrQualityLevel: Int = 2,
    var font: TranslationFont = TranslationFont.DEFAULT_BOLD,
    var colorMode: TranslationColorMode = TranslationColorMode.ORIGINAL,
    /** 50..200, default 100 */
    var textScalePercent: Int = 100,
    var casingMode: TextCasingMode = TextCasingMode.ORIGINAL,
    var blurBeforeTranslate: Boolean = false,
    var useRealInpaintingForGradients: Boolean = true,
    var matchTextGradient: Boolean = true,
    var inpaintRadius: Int = 5
)

data class ShieldSettings(
    var enabled: Boolean = true,
    var blockTrackers: Boolean = true,
    var blockPopups: Boolean = true,
    var cosmeticFiltering: Boolean = true,
    var antiAdblockBypass: Boolean = true,
    var totalBlocked: Long = 0L,
    var estimatedBytesSaved: Long = 0L,
    var estimatedTimeSavedMs: Long = 0L,
    var disabledHosts: MutableSet<String> = mutableSetOf(),
    var customBlockedSelectors: MutableMap<String, MutableList<String>> = mutableMapOf()
)

data class BrowserSettings(
    var searchEngineUrl: String = "https://www.google.com/search?q=",
    var searchEngineName: String = "Google",
    var desktopMode: Boolean = false,
    var autoScrollSpeedPx: Int = 10,
    var komgaServerUrl: String = "",
    var komgaUsername: String = "",
    var komgaPassword: String = ""
)

/** Represents a detected speech bubble / text block inside a manga page */
data class DetectedBubble(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val lines: List<LineBox>,
    val originalText: String,
    var translatedText: String = "",
    val scriptCode: String = "en",
    val avgAngleDeg: Float = 0f,
    val confidence: Float = 1f,
    var bubbleType: BubbleType = BubbleType.SOLID_WHITE,
    var backgroundColor: Int = 0xFFFFFFFF.toInt(),
    var textColor: Int = 0xFF111111.toInt(),
    var hasTextGradient: Boolean = false,
    var textGradientStart: Int = 0xFF111111.toInt(),
    var textGradientMid: Int = 0xFF111111.toInt(),
    var textGradientEnd: Int = 0xFF111111.toInt(),
    var textGradientVertical: Boolean = true,
    /** Safe interior bounding box strictly inside detected speech bubble border: [left, top, right, bottom] */
    var safeInnerRect: IntArray? = null
) {
    val width: Int get() = (right - left).coerceAtLeast(1)
    val height: Int get() = (bottom - top).coerceAtLeast(1)
}

data class LineBox(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val text: String,
    val polygon: List<Pair<Int, Int>> = emptyList()
)

enum class BubbleType {
    /** Solid white/light bubble -> crisp solid mask fill */
    SOLID_WHITE,
    /** Solid black/dark bubble -> crisp solid mask fill */
    SOLID_BLACK,
    /** Multi-color, gradient, or complex art/SFX -> REAL pixel removal + OpenCV inpainting! */
    GRADIENT_OR_COMPLEX
}
