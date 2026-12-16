package com.screentext.scanner.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.screentext.scanner.data.ExportResult
import com.screentext.scanner.data.OcrLanguage
import com.screentext.scanner.data.ScanMode
import com.screentext.scanner.data.ScannerPrefs
import com.screentext.scanner.data.SwipeDirection
import com.screentext.scanner.data.TextExporter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.abs

class ScannerAccessibilityService : AccessibilityService() {

    interface ScanListener {
        fun onOverlayVisibilityRequest(hidden: Boolean) {}
        fun onScanProgress(isScanning: Boolean, isPaused: Boolean, pageCount: Int, message: String) {}
        fun onScanFinished(result: ExportResult?, reason: String) {}
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val latinRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }
    private val chineseRecognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    private fun getActiveRecognizer(): TextRecognizer {
        return when (prefs.ocrLanguage) {
            OcrLanguage.CHINESE -> chineseRecognizer
            OcrLanguage.LATIN -> latinRecognizer
        }
    }

    private lateinit var prefs: ScannerPrefs
    private var scanJob: Job? = null

    @Volatile
    var isScanning: Boolean = false
        private set

    @Volatile
    var isPaused: Boolean = false
        private set

    @Volatile
    private var currentPageCount: Int = 0

    override fun onServiceConnected() {
        super.onServiceConnected()
        prefs = ScannerPrefs(this)
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Scanning is triggered explicitly by the user via the floating logo.
    }

    override fun onInterrupt() {
        stopScanning("Dịch vụ trợ năng bị gián đoạn")
    }

    override fun onDestroy() {
        stopScanning("Dịch vụ đã dừng")
        latinRecognizer.close()
        chineseRecognizer.close()
        serviceScope.cancel()
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    fun startScanning() {
        if (isScanning) return
        isScanning = true
        isPaused = false
        currentPageCount = 0

        scanJob = serviceScope.launch {
            val pages = mutableListOf<String>()
            val verticalMergedLines = mutableListOf<String>()
            val isVerticalScroll = prefs.swipeDirection == SwipeDirection.BOTTOM_TO_TOP
            var stopReason = "Đã dừng quét"

            try {
                val regionLabel = if (prefs.useFixedRegion) "vùng cố định" else "toàn màn hình"
                notifyProgress(true, false, 0, "Bắt đầu quét ($regionLabel)...")
                var previousSignature: IntArray? = null
                var previousAccessibilityText: String? = null
                var unchangedSinceMs: Long? = null
                var lastScreenshotStartMs = 0L

                while (isActive && isScanning) {
                    while (isActive && isScanning && isPaused) {
                        delay(150L)
                    }
                    if (!isActive || !isScanning) break

                    val mode = prefs.scanMode
                    val direction = prefs.swipeDirection

                    if (mode == ScanMode.OCR) {
                        // Respect Android 11+ ~1000ms screenshot interval without wasting extra time
                        if (lastScreenshotStartMs > 0L) {
                            val elapsedSinceCapture = System.currentTimeMillis() - lastScreenshotStartMs
                            val waitNeeded = MIN_SCREENSHOT_INTERVAL_MS - elapsedSinceCapture
                            if (waitNeeded > 0L) {
                                delay(waitNeeded)
                            }
                        }
                        if (!isActive || !isScanning) break

                        lastScreenshotStartMs = System.currentTimeMillis()
                        val fullBitmap = captureScreenBitmapWithRetry()
                        if (fullBitmap == null) {
                            stopReason = "Không thể chụp màn hình (hãy thử lại)"
                            break
                        }

                        val cropRect = prefs.getPixelRegion(fullBitmap.width, fullBitmap.height)
                        val croppedBitmap = cropBitmapSafe(fullBitmap, cropRect)

                        // Compute similarity signature on the scanned area (or middle 80% if full screen)
                        val compareBitmap = if (prefs.useFixedRegion) {
                            croppedBitmap
                        } else {
                            val safeRect = Rect(
                                0,
                                (fullBitmap.height * 0.10f).toInt(),
                                fullBitmap.width,
                                (fullBitmap.height * 0.90f).toInt()
                            )
                            cropBitmapSafe(fullBitmap, safeRect)
                        }

                        val currentSignature = withContext(Dispatchers.Default) {
                            computeGrayscaleSignature(compareBitmap)
                        }
                        if (compareBitmap !== croppedBitmap && compareBitmap !== fullBitmap) {
                            compareBitmap.recycle()
                        }
                        if (croppedBitmap !== fullBitmap) {
                            fullBitmap.recycle()
                        }

                        // Detect if screen didn't move after swipe/scroll
                        if (previousSignature != null) {
                            val similarity = computeSimilarity(previousSignature, currentSignature)
                            if (similarity >= END_SIMILARITY_THRESHOLD) {
                                croppedBitmap.recycle()
                                val now = System.currentTimeMillis()
                                val firstUnchanged = unchangedSinceMs ?: now
                                unchangedSinceMs = firstUnchanged
                                val stuckElapsed = now - firstUnchanged

                                val timeoutMs = if (direction == SwipeDirection.BOTTOM_TO_TOP) {
                                    VERTICAL_NO_SCROLL_TIMEOUT_MS
                                } else {
                                    HORIZONTAL_NO_SWIPE_TIMEOUT_MS
                                }

                                if (stuckElapsed >= timeoutMs) {
                                    stopReason = if (direction == SwipeDirection.BOTTOM_TO_TOP) {
                                        "Đã đến cuối trang (không cuộn được trong 3s)"
                                    } else {
                                        "Đã đến trang cuối (không thể vuốt tiếp)"
                                    }
                                    break
                                } else {
                                    // Retry scrolling in case content was still loading
                                    performSwipe(direction)
                                    delay(350L)
                                    continue
                                }
                            }
                        }

                        unchangedSinceMs = null
                        previousSignature = currentSignature

                        // Run OCR in parallel while performing the next scroll/swipe for maximum speed!
                        val ocrDeferred = async(Dispatchers.Default) {
                            try {
                                runOcrOnBitmap(croppedBitmap)
                            } finally {
                                croppedBitmap.recycle()
                            }
                        }

                        // Check pause before swiping
                        while (isActive && isScanning && isPaused) {
                            delay(150L)
                        }
                        if (!isActive || !isScanning) {
                            val lastPageText = ocrDeferred.await()
                            appendPageText(pages, verticalMergedLines, lastPageText, isVerticalScroll)
                            break
                        }

                        // Perform swipe/scroll immediately while OCR is running
                        val swiped = performSwipe(direction)

                        // Collect OCR result (usually already finished by now)
                        val pageText = ocrDeferred.await()
                        appendPageText(pages, verticalMergedLines, pageText, isVerticalScroll)
                        currentPageCount++
                        notifyProgress(true, isPaused, currentPageCount, "Đã quét màn $currentPageCount")

                        if (!swiped) {
                            stopReason = "Không thể thực hiện thao tác cuộn/vuốt"
                            break
                        }

                        // Wait user-configured settle delay after swipe animation
                        delay(prefs.swipeDelayMs)
                    } else {
                        // Accessibility Node Tree Mode
                        val screenSize = getScreenSize()
                        val cropRect = prefs.getPixelRegion(screenSize.first, screenSize.second)
                        val pageText = extractAccessibilityText(cropRect)

                        if (previousAccessibilityText != null && pageText == previousAccessibilityText) {
                            val now = System.currentTimeMillis()
                            val firstUnchanged = unchangedSinceMs ?: now
                            unchangedSinceMs = firstUnchanged
                            val timeoutMs = if (direction == SwipeDirection.BOTTOM_TO_TOP) {
                                VERTICAL_NO_SCROLL_TIMEOUT_MS
                            } else {
                                HORIZONTAL_NO_SWIPE_TIMEOUT_MS
                            }
                            if (now - firstUnchanged >= timeoutMs) {
                                stopReason = "Đã đến cuối trang (không thể cuộn tiếp)"
                                break
                            } else {
                                performSwipe(direction)
                                delay(400L)
                                continue
                            }
                        }

                        unchangedSinceMs = null
                        previousAccessibilityText = pageText

                        appendPageText(pages, verticalMergedLines, pageText, isVerticalScroll)
                        currentPageCount++
                        notifyProgress(true, isPaused, currentPageCount, "Đã quét màn $currentPageCount")

                        if (!isActive || !isScanning) break
                        while (isActive && isScanning && isPaused) {
                            delay(150L)
                        }
                        if (!isActive || !isScanning) break

                        val swiped = performSwipe(direction)
                        if (!swiped) {
                            stopReason = "Không thể thực hiện thao tác cuộn/vuốt"
                            break
                        }
                        delay(prefs.swipeDelayMs)
                    }
                }
            } catch (_: CancellationException) {
                stopReason = "Người dùng đã dừng quét"
            } catch (e: Exception) {
                stopReason = "Lỗi khi quét: ${e.message ?: "Không rõ"}"
            } finally {
                isScanning = false
                isPaused = false
                notifyOverlayHidden(false)

                val finalPages = if (isVerticalScroll && !prefs.includePageHeaders) {
                    if (verticalMergedLines.isNotEmpty()) {
                        listOf(verticalMergedLines.joinToString("\n"))
                    } else {
                        emptyList()
                    }
                } else {
                    pages
                }

                val exportResult = if (finalPages.isNotEmpty()) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        TextExporter.exportToTxt(
                            context = this@ScannerAccessibilityService,
                            pages = finalPages,
                            includePageHeaders = prefs.includePageHeaders
                        )
                    }
                } else {
                    null
                }

                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    notifyProgress(false, false, currentPageCount, stopReason)
                    notifyFinished(exportResult, stopReason)
                }
            }
        }
    }

    fun togglePause(): Boolean {
        if (!isScanning) return false
        isPaused = !isPaused
        val msg = if (isPaused) {
            "Tạm dừng ở trang $currentPageCount"
        } else {
            "Tiếp tục quét từ trang $currentPageCount..."
        }
        notifyProgress(true, isPaused, currentPageCount, msg)
        return isPaused
    }

    fun stopScanning(reason: String = "Người dùng đã dừng quét") {
        if (!isScanning) return
        isScanning = false
        isPaused = false
        scanJob?.cancel(CancellationException(reason))
    }

    private suspend fun captureScreenBitmapWithRetry(): Bitmap? {
        for (attempt in 0 until 2) {
            notifyOverlayHidden(true)
            delay(180L)
            val result = takeScreenshotOnce()
            notifyOverlayHidden(false)

            when (result) {
                is CaptureResult.Success -> return result.bitmap
                is CaptureResult.RateLimited -> {
                    delay(700L)
                }
                is CaptureResult.Error -> {
                    if (attempt == 0) delay(400L) else return null
                }
            }
        }
        return null
    }

    private sealed class CaptureResult {
        data class Success(val bitmap: Bitmap) : CaptureResult()
        data object RateLimited : CaptureResult()
        data class Error(val code: Int) : CaptureResult()
    }

    private suspend fun takeScreenshotOnce(): CaptureResult =
        suspendCancellableCoroutine { cont ->
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val buffer = screenshot.hardwareBuffer
                        try {
                            val hwBitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                            val swBitmap = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                            hwBitmap?.recycle()
                            if (swBitmap != null) {
                                if (cont.isActive) cont.resume(CaptureResult.Success(swBitmap))
                            } else {
                                if (cont.isActive) cont.resume(CaptureResult.Error(-1))
                            }
                        } catch (_: Exception) {
                            if (cont.isActive) cont.resume(CaptureResult.Error(-2))
                        } finally {
                            buffer.close()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        if (!cont.isActive) return
                        if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                            cont.resume(CaptureResult.RateLimited)
                        } else {
                            cont.resume(CaptureResult.Error(errorCode))
                        }
                    }
                }
            )
        }

    private suspend fun runOcrOnBitmap(bitmap: Bitmap): String =
        suspendCancellableCoroutine { cont ->
            val inputImage = InputImage.fromBitmap(bitmap, 0)
            getActiveRecognizer().process(inputImage)
                .addOnSuccessListener { visionText ->
                    if (cont.isActive) {
                        cont.resume(formatVisionText(visionText))
                    }
                }
                .addOnFailureListener {
                    if (cont.isActive) {
                        cont.resume("")
                    }
                }
        }

    private fun formatVisionText(visionText: Text): String {
        val lines = visionText.textBlocks
            .flatMap { it.lines }
            .sortedWith(
                compareBy<Text.Line>(
                    { (it.boundingBox?.top ?: 0) / 24 },
                    { it.boundingBox?.left ?: 0 }
                )
            )
        return lines.joinToString("\n") { it.text.trim() }.trim()
    }

    private fun extractAccessibilityText(cropRect: Rect): String {
        val root = rootInActiveWindow ?: return ""
        val collected = mutableListOf<Pair<Rect, String>>()
        collectNodeText(root, cropRect, collected)

        // Sort top-to-bottom, then left-to-right
        collected.sortWith(compareBy({ it.first.top / 24 }, { it.first.left }))

        val deduplicated = mutableListOf<String>()
        for ((_, text) in collected) {
            if (deduplicated.lastOrNull() != text) {
                deduplicated.add(text)
            }
        }
        return deduplicated.joinToString("\n")
    }

    private fun collectNodeText(
        node: AccessibilityNodeInfo?,
        cropRect: Rect,
        out: MutableList<Pair<Rect, String>>
    ) {
        if (node == null || !node.isVisibleToUser) return

        val bounds = Rect()
        node.getBoundsInScreen(bounds)

        if (!bounds.isEmpty && Rect.intersects(bounds, cropRect)) {
            val text = node.text?.toString()?.trim()
            if (!text.isNullOrEmpty()) {
                // Only include if node center is inside cropRect (avoids partial edge noise)
                if (!prefs.useFixedRegion || cropRect.contains(bounds.centerX(), bounds.centerY())) {
                    out.add(bounds to text)
                }
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) {
                collectNodeText(child, cropRect, out)
            }
        }
    }

    private fun appendPageText(
        pages: MutableList<String>,
        verticalMergedLines: MutableList<String>,
        pageText: String,
        isVerticalScroll: Boolean
    ) {
        pages.add(pageText)
        if (isVerticalScroll) {
            TextExporter.mergeVerticalPageLines(verticalMergedLines, pageText)
        }
    }

    private suspend fun performSwipe(direction: SwipeDirection): Boolean =
        suspendCancellableCoroutine { cont ->
            val (width, height) = getScreenSize()

            val gesture = when (direction) {
                SwipeDirection.RIGHT_TO_LEFT -> {
                    val y = height * 0.50f
                    val path = Path().apply {
                        moveTo(width * 0.82f, y)
                        lineTo(width * 0.18f, y)
                    }
                    val stroke = GestureDescription.StrokeDescription(path, 0L, 280L)
                    GestureDescription.Builder().addStroke(stroke).build()
                }

                SwipeDirection.LEFT_TO_RIGHT -> {
                    val y = height * 0.50f
                    val path = Path().apply {
                        moveTo(width * 0.18f, y)
                        lineTo(width * 0.82f, y)
                    }
                    val stroke = GestureDescription.StrokeDescription(path, 0L, 280L)
                    GestureDescription.Builder().addStroke(stroke).build()
                }

                SwipeDirection.BOTTOM_TO_TOP -> {
                    // Scroll smoothly inside the active scan region (~78% of region height)
                    // with a 90ms hold at the end to kill fling momentum (no skipped lines!)
                    val region = prefs.getPixelRegion(width, height)
                    val x = region.centerX().toFloat().coerceIn(width * 0.15f, width * 0.85f)
                    val regionH = region.height().toFloat().coerceAtLeast(height * 0.30f)
                    val startY = (region.bottom - regionH * 0.08f).coerceIn(height * 0.25f, height * 0.90f)
                    val scrollDist = regionH * 0.78f
                    val endY = (startY - scrollDist).coerceAtLeast(height * 0.08f)

                    val dragPath = Path().apply {
                        moveTo(x, startY)
                        lineTo(x, endY)
                    }
                    val holdPath = Path().apply {
                        moveTo(x, endY)
                        lineTo(x, endY)
                    }
                    val dragStroke = GestureDescription.StrokeDescription(dragPath, 0L, 240L, true)
                    val holdStroke = dragStroke.continueStroke(holdPath, 0L, 90L, false)
                    val dragGesture = GestureDescription.Builder().addStroke(dragStroke).build()
                    val holdGesture = GestureDescription.Builder().addStroke(holdStroke).build()

                    val dispatched = dispatchGesture(
                        dragGesture,
                        object : GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                val holdDispatched = dispatchGesture(
                                    holdGesture,
                                    object : GestureResultCallback() {
                                        override fun onCompleted(g: GestureDescription?) {
                                            if (cont.isActive) cont.resume(true)
                                        }

                                        override fun onCancelled(g: GestureDescription?) {
                                            if (cont.isActive) cont.resume(false)
                                        }
                                    },
                                    mainHandler
                                )
                                if (!holdDispatched && cont.isActive) cont.resume(false)
                            }

                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                if (cont.isActive) cont.resume(false)
                            }
                        },
                        mainHandler
                    )
                    if (!dispatched && cont.isActive) cont.resume(false)
                    return@suspendCancellableCoroutine
                }
            }

            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                mainHandler
            )

            if (!dispatched && cont.isActive) {
                cont.resume(false)
            }
        }

    private fun cropBitmapSafe(source: Bitmap, rect: Rect): Bitmap {
        val left = rect.left.coerceIn(0, source.width - 1)
        val top = rect.top.coerceIn(0, source.height - 1)
        val width = rect.width().coerceIn(1, source.width - left)
        val height = rect.height().coerceIn(1, source.height - top)
        return if (left == 0 && top == 0 && width == source.width && height == source.height) {
            source
        } else {
            Bitmap.createBitmap(source, left, top, width, height)
        }
    }

    private fun computeGrayscaleSignature(bitmap: Bitmap): IntArray {
        val scaled = Bitmap.createScaledBitmap(bitmap, SIGNATURE_SIZE, SIGNATURE_SIZE, true)
        val pixels = IntArray(SIGNATURE_SIZE * SIGNATURE_SIZE)
        scaled.getPixels(pixels, 0, SIGNATURE_SIZE, 0, 0, SIGNATURE_SIZE, SIGNATURE_SIZE)
        if (scaled !== bitmap) scaled.recycle()

        val gray = IntArray(pixels.size)
        for (i in pixels.indices) {
            val c = pixels[i]
            gray[i] = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
        }
        return gray
    }

    private fun computeSimilarity(a: IntArray, b: IntArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var same = 0
        for (i in a.indices) {
            if (abs(a[i] - b[i]) <= PIXEL_DIFF_TOLERANCE) {
                same++
            }
        }
        return same.toFloat() / a.size.toFloat()
    }

    private fun getScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }
    }

    private fun notifyOverlayHidden(hidden: Boolean) {
        listeners.forEach { it.onOverlayVisibilityRequest(hidden) }
    }

    private fun notifyProgress(isScanning: Boolean, isPaused: Boolean, pageCount: Int, message: String) {
        listeners.forEach { it.onScanProgress(isScanning, isPaused, pageCount, message) }
    }

    private fun notifyFinished(result: ExportResult?, reason: String) {
        listeners.forEach { it.onScanFinished(result, reason) }
    }

    companion object {
        private const val SIGNATURE_SIZE = 32
        private const val PIXEL_DIFF_TOLERANCE = 8
        private const val END_SIMILARITY_THRESHOLD = 0.985f
        private const val MIN_SCREENSHOT_INTERVAL_MS = 1020L
        private const val VERTICAL_NO_SCROLL_TIMEOUT_MS = 3000L
        private const val HORIZONTAL_NO_SWIPE_TIMEOUT_MS = 1200L

        @Volatile
        var instance: ScannerAccessibilityService? = null
            private set

        private val listeners = mutableSetOf<ScanListener>()

        fun addListener(listener: ScanListener) {
            listeners.add(listener)
        }

        fun removeListener(listener: ScanListener) {
            listeners.remove(listener)
        }
    }
}
