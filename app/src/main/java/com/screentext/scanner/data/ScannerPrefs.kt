package com.screentext.scanner.data

import android.content.Context
import android.graphics.Rect
import android.graphics.RectF

enum class SwipeDirection(val key: String, val label: String) {
    BOTTOM_TO_TOP("bottom_to_top", "Cuộn dọc đều + Tự bôi đen (như lăn chuột)"),
    RIGHT_TO_LEFT("right_to_left", "Vuốt ngang sang trang phải (kéo phải → trái)"),
    LEFT_TO_RIGHT("left_to_right", "Vuốt ngang sang trang trái (kéo trái → phải)");

    companion object {
        fun fromKey(key: String?): SwipeDirection =
            entries.firstOrNull { it.key == key } ?: BOTTOM_TO_TOP
    }
}

enum class ScanMode(val key: String, val label: String) {
    OCR("ocr", "Quét ảnh OCR (hoạt động trên mọi app, truyện, ảnh)"),
    ACCESSIBILITY("accessibility", "Đọc chữ hệ thống (nhanh, chuẩn với app văn bản)");

    companion object {
        fun fromKey(key: String?): ScanMode =
            entries.firstOrNull { it.key == key } ?: OCR
    }
}

enum class OcrLanguage(val key: String, val label: String) {
    CHINESE("chinese", "Tiếng Trung (Trung + Anh / số)"),
    LATIN("latin", "Tiếng Việt / Latin");

    companion object {
        fun fromKey(key: String?): OcrLanguage =
            entries.firstOrNull { it.key == key } ?: CHINESE
    }
}

class ScannerPrefs(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var useFixedRegion: Boolean
        get() = prefs.getBoolean(KEY_USE_FIXED_REGION, false)
        set(value) = prefs.edit().putBoolean(KEY_USE_FIXED_REGION, value).apply()

    var swipeDirection: SwipeDirection
        get() = SwipeDirection.fromKey(prefs.getString(KEY_SWIPE_DIRECTION, null))
        set(value) = prefs.edit().putString(KEY_SWIPE_DIRECTION, value.key).apply()

    var scanMode: ScanMode
        get() = ScanMode.fromKey(prefs.getString(KEY_SCAN_MODE, null))
        set(value) = prefs.edit().putString(KEY_SCAN_MODE, value.key).apply()

    var ocrLanguage: OcrLanguage
        get() = OcrLanguage.fromKey(prefs.getString(KEY_OCR_LANGUAGE, null))
        set(value) = prefs.edit().putString(KEY_OCR_LANGUAGE, value.key).apply()

    var swipeDelayMs: Long
        get() = prefs.getLong(KEY_SWIPE_DELAY_MS, 400L).coerceIn(150L, 3000L)
        set(value) = prefs.edit().putLong(KEY_SWIPE_DELAY_MS, value.coerceIn(150L, 3000L)).apply()

    /**
     * Smooth vertical scroll speed level: 1 (rất chậm, đều) .. 10 (nhanh). Default = 4.
     */
    var scrollSpeedLevel: Int
        get() = prefs.getInt(KEY_SCROLL_SPEED_LEVEL, 4).coerceIn(1, 10)
        set(value) = prefs.edit().putInt(KEY_SCROLL_SPEED_LEVEL, value.coerceIn(1, 10)).apply()

    /**
     * Automatically slows/matches vertical scroll speed to actual OCR processing time.
     */
    var autoMatchOcrSpeed: Boolean
        get() = prefs.getBoolean(KEY_AUTO_MATCH_OCR_SPEED, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_MATCH_OCR_SPEED, value).apply()

    /**
     * Show live translucent text highlights ("bôi đen") over recognized lines while scanning.
     */
    var showLiveHighlight: Boolean
        get() = prefs.getBoolean(KEY_SHOW_LIVE_HIGHLIGHT, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_LIVE_HIGHLIGHT, value).apply()

    /**
     * Converts scrollSpeedLevel (1..10) to smooth drag duration (ms) like steady mouse-wheel scrolling.
     * Slower level -> longer drag duration (slower steady glide).
     */
    fun getVerticalDragDurationMs(lastOcrDurationMs: Long): Long {
        val baseMs = when (scrollSpeedLevel) {
            1 -> 1800L
            2 -> 1550L
            3 -> 1300L
            4 -> 1100L
            5 -> 950L
            6 -> 820L
            7 -> 700L
            8 -> 600L
            9 -> 500L
            else -> 420L
        }
        return if (autoMatchOcrSpeed) {
            maxOf(baseMs, (lastOcrDurationMs * 2.8).toLong().coerceIn(700L, 2200L))
        } else {
            baseMs
        }
    }

    /**
     * Scroll step fraction of scan region height (smaller step at slow speed for smoother rolling).
     */
    fun getVerticalScrollStepFraction(): Float {
        return when {
            scrollSpeedLevel <= 2 -> 0.48f
            scrollSpeedLevel <= 5 -> 0.56f
            scrollSpeedLevel <= 8 -> 0.64f
            else -> 0.70f
        }
    }

    var includePageHeaders: Boolean
        get() = prefs.getBoolean(KEY_INCLUDE_PAGE_HEADERS, false)
        set(value) = prefs.edit().putBoolean(KEY_INCLUDE_PAGE_HEADERS, value).apply()

    /**
     * Normalized scan region [0f..1f] relative to full screen dimensions.
     */
    fun getNormalizedRegion(): RectF {
        val left = prefs.getFloat(KEY_REGION_LEFT, 0.08f).coerceIn(0f, 0.95f)
        val top = prefs.getFloat(KEY_REGION_TOP, 0.15f).coerceIn(0f, 0.95f)
        val right = prefs.getFloat(KEY_REGION_RIGHT, 0.92f).coerceIn(left + 0.05f, 1f)
        val bottom = prefs.getFloat(KEY_REGION_BOTTOM, 0.85f).coerceIn(top + 0.05f, 1f)
        return RectF(left, top, right, bottom)
    }

    fun setNormalizedRegion(rect: RectF) {
        val left = rect.left.coerceIn(0f, 0.95f)
        val top = rect.top.coerceIn(0f, 0.95f)
        val right = rect.right.coerceIn(left + 0.05f, 1f)
        val bottom = rect.bottom.coerceIn(top + 0.05f, 1f)
        prefs.edit()
            .putFloat(KEY_REGION_LEFT, left)
            .putFloat(KEY_REGION_TOP, top)
            .putFloat(KEY_REGION_RIGHT, right)
            .putFloat(KEY_REGION_BOTTOM, bottom)
            .apply()
    }

    fun getPixelRegion(screenWidth: Int, screenHeight: Int): Rect {
        if (!useFixedRegion) {
            return Rect(0, 0, screenWidth, screenHeight)
        }
        return getFixedPixelRegion(screenWidth, screenHeight)
    }

    /**
     * Always returns the user-configured fixed frame rect in physical pixels
     * (used by manual continuous capture mode with the 4 red borders).
     */
    fun getFixedPixelRegion(screenWidth: Int, screenHeight: Int): Rect {
        val norm = getNormalizedRegion()
        val left = (norm.left * screenWidth).toInt().coerceIn(0, screenWidth - 1)
        val top = (norm.top * screenHeight).toInt().coerceIn(0, screenHeight - 1)
        val right = (norm.right * screenWidth).toInt().coerceIn(left + 1, screenWidth)
        val bottom = (norm.bottom * screenHeight).toInt().coerceIn(top + 1, screenHeight)
        return Rect(left, top, right, bottom)
    }

    fun getRegionSummary(): String {
        if (!useFixedRegion) return "Toàn màn hình"
        val r = getNormalizedRegion()
        val wPct = ((r.right - r.left) * 100).toInt()
        val hPct = ((r.bottom - r.top) * 100).toInt()
        val xPct = (r.left * 100).toInt()
        val yPct = (r.top * 100).toInt()
        return "Vùng cố định: X=${xPct}%, Y=${yPct}%, Rộng=${wPct}%, Cao=${hPct}%"
    }

    companion object {
        private const val PREFS_NAME = "screen_text_scanner_prefs"
        private const val KEY_USE_FIXED_REGION = "use_fixed_region"
        private const val KEY_SWIPE_DIRECTION = "swipe_direction"
        private const val KEY_SCAN_MODE = "scan_mode"
        private const val KEY_OCR_LANGUAGE = "ocr_language"
        private const val KEY_SWIPE_DELAY_MS = "swipe_delay_ms"
        private const val KEY_SCROLL_SPEED_LEVEL = "scroll_speed_level"
        private const val KEY_AUTO_MATCH_OCR_SPEED = "auto_match_ocr_speed"
        private const val KEY_SHOW_LIVE_HIGHLIGHT = "show_live_highlight"
        private const val KEY_INCLUDE_PAGE_HEADERS = "include_page_headers_v2"
        private const val KEY_REGION_LEFT = "region_left"
        private const val KEY_REGION_TOP = "region_top"
        private const val KEY_REGION_RIGHT = "region_right"
        private const val KEY_REGION_BOTTOM = "region_bottom"
    }
}
