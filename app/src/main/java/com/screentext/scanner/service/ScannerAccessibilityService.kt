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
import android.view.KeyEvent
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
import com.screentext.scanner.data.LiveTxtSession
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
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
        fun onScanProgress(isScanning: Boolean, pageCount: Int, message: String) {}
        fun onHighlightLines(screenRects: List<Rect>, clipToFrame: Boolean) {}
        fun onAnimateHighlightScroll(deltaY: Float, durationMs: Long) {}
        fun onManualCaptureStateChanged(active: Boolean, shotCount: Int, isSaving: Boolean) {}
        fun onScanFinished(result: ExportResult?, reason: String) {}
    }

    private data class OcrOutput(
        val text: String,
        val screenBoxes: List<Rect>
    )

    private data class ManualShotJob(
        val bitmap: Bitmap,
        val cropRect: Rect
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val latinRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }
    private val chineseRecognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    private lateinit var prefs: ScannerPrefs
    private var scanJob: Job? = null

    @Volatile
    var isScanning: Boolean = false
        private set

    @Volatile
    private var currentPageCount: Int = 0

    // --- Manual Continuous Capture Mode state ---
    @Volatile
    var isManualCaptureMode: Boolean = false
        private set

    @Volatile
    private var isTakingManualShot: Boolean = false

    @Volatile
    private var manualShotCount: Int = 0

    private var lastManualScreenshotMs: Long = 0L
    private var manualLiveSession: LiveTxtSession? = null
    private var manualOcrChannel: Channel<ManualShotJob>? = null
    private var manualOcrWorkerJob: Job? = null
    private val manualMergedLines = mutableListOf<String>()
    private val manualRawPages = mutableListOf<String>()

    private fun getActiveRecognizer(): TextRecognizer {
        return when (prefs.ocrLanguage) {
            OcrLanguage.CHINESE -> chineseRecognizer
            OcrLanguage.LATIN -> latinRecognizer
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        prefs = ScannerPrefs(this)
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Scanning is triggered explicitly by the user via the floating logo.
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event == null) return false
        // Universal Volume Down button stops ANY active mode immediately and saves the .txt file!
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && (isScanning || isManualCaptureMode)) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (isScanning) {
                    stopScanning("Đã dừng bằng nút Giảm âm lượng & lưu file .txt")
                }
                if (isManualCaptureMode) {
                    finishManualCaptureMode()
                }
            }
            // Consume both ACTION_DOWN and ACTION_UP so system volume bar does not appear
            return true
        }
        return super.onKeyEvent(event)
    }

    override fun onInterrupt() {
        stopScanning("Dịch vụ trợ năng bị gián đoạn")
        if (isManualCaptureMode) {
            finishManualCaptureMode()
        }
    }

    override fun onDestroy() {
        stopScanning("Dịch vụ đã dừng")
        if (isManualCaptureMode) {
            finishManualCaptureMode()
        }
        latinRecognizer.close()
        chineseRecognizer.close()
        serviceScope.cancel()
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    // =========================================================================
    // AUTO-SCAN MODE (Smooth vertical scroll + live highlight OR horizontal swipe)
    // Stop anytime with Volume Down OR 1 tap on the red floating logo
    // =========================================================================

    fun startScanning() {
        if (isScanning) return
        if (isManualCaptureMode) {
            finishManualCaptureMode()
        }
        isScanning = true
        currentPageCount = 0

        scanJob = serviceScope.launch {
            val pages = mutableListOf<String>()
            val verticalMergedLines = mutableListOf<String>()
            val isVerticalScroll = prefs.swipeDirection == SwipeDirection.BOTTOM_TO_TOP
            var stopReason = "Đã dừng quét"

            try {
                val regionLabel = if (prefs.useFixedRegion) "vùng khung đỏ" else "toàn màn hình"
                notifyProgress(true, 0, "Đang quét ($regionLabel) — Giảm âm lượng để dừng & lưu")
                var previousSignature: IntArray? = null
                var previousAccessibilityText: String? = null
                var unchangedSinceMs: Long? = null
                var lastScreenshotStartMs = 0L
                var lastOcrDurationMs = 300L

                while (isActive && isScanning) {
                    val mode = prefs.scanMode
                    val direction = prefs.swipeDirection

                    if (mode == ScanMode.OCR) {
                        if (lastScreenshotStartMs > 0L) {
                            val elapsed = System.currentTimeMillis() - lastScreenshotStartMs
                            val waitNeeded = MIN_SCREENSHOT_INTERVAL_MS - elapsed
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
                                    performSwipe(direction, lastOcrDurationMs)
                                    delay(350L)
                                    continue
                                }
                            }
                        }

                        unchangedSinceMs = null
                        previousSignature = currentSignature

                        // Run OCR fully and measure duration so smooth scroll auto-matches OCR speed
                        val ocrStartMs = System.currentTimeMillis()
                        val ocrOutput = try {
                            withContext(Dispatchers.Default) {
                                runOcrOnBitmap(croppedBitmap, cropRect, getActiveRecognizer())
                            }
                        } finally {
                            croppedBitmap.recycle()
                        }
                        lastOcrDurationMs = (System.currentTimeMillis() - ocrStartMs).coerceIn(120L, 1500L)

                        appendPageText(pages, verticalMergedLines, ocrOutput.text, isVerticalScroll)
                        currentPageCount++
                        notifyProgress(true, currentPageCount, "Đã quét màn $currentPageCount")

                        // Show live translucent highlight ("bôi đen") over every recognized line inside the frame!
                        if (prefs.showLiveHighlight && ocrOutput.screenBoxes.isNotEmpty()) {
                            notifyHighlightLines(ocrOutput.screenBoxes, prefs.useFixedRegion)
                            delay(HIGHLIGHT_PREVIEW_MS)
                        }

                        if (!isActive || !isScanning) break

                        val swiped = performSwipe(direction, lastOcrDurationMs)
                        if (!swiped) {
                            stopReason = "Không thể thực hiện thao tác cuộn/vuốt"
                            break
                        }

                        // Brief settle pause after smooth scroll
                        delay(prefs.swipeDelayMs)
                    } else {
                        // Accessibility Node Tree Mode
                        val screenSize = getScreenSize()
                        val cropRect = prefs.getPixelRegion(screenSize.first, screenSize.second)
                        val accOutput = extractAccessibilityText(cropRect)

                        if (previousAccessibilityText != null && accOutput.text == previousAccessibilityText) {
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
                                performSwipe(direction, 250L)
                                delay(350L)
                                continue
                            }
                        }

                        unchangedSinceMs = null
                        previousAccessibilityText = accOutput.text

                        appendPageText(pages, verticalMergedLines, accOutput.text, isVerticalScroll)
                        currentPageCount++
                        notifyProgress(true, currentPageCount, "Đã quét màn $currentPageCount")

                        if (prefs.showLiveHighlight && accOutput.screenBoxes.isNotEmpty()) {
                            notifyHighlightLines(accOutput.screenBoxes, prefs.useFixedRegion)
                            delay(HIGHLIGHT_PREVIEW_MS)
                        }

                        if (!isActive || !isScanning) break

                        val swiped = performSwipe(direction, 250L)
                        if (!swiped) {
                            stopReason = "Không thể thực hiện thao tác cuộn/vuốt"
                            break
                        }
                        delay(prefs.swipeDelayMs)
                    }
                }
            } catch (_: CancellationException) {
                stopReason = "Đã dừng quét & lưu file"
            } catch (e: Exception) {
                stopReason = "Lỗi khi quét: ${e.message ?: "Không rõ"}"
            } finally {
                isScanning = false
                notifyOverlayHidden(false)
                notifyHighlightLines(emptyList(), false)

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
                    notifyProgress(false, currentPageCount, stopReason)
                    notifyFinished(exportResult, stopReason)
                }
            }
        }
    }

    fun stopScanning(reason: String = "Đã dừng quét & lưu file") {
        if (!isScanning) return
        isScanning = false
        scanJob?.cancel(CancellationException(reason))
    }

    // =========================================================================
    // MANUAL CONTINUOUS CAPTURE MODE (Red 4-border frame + Translucent shutter
    // + Chinese OCR per shot -> live append to single .txt + Volume Down exit)
    // =========================================================================

    fun startManualCaptureMode() {
        if (isScanning) {
            stopScanning("Chuyển sang chế độ chụp liên tục")
        }
        if (isManualCaptureMode) return

        isManualCaptureMode = true
        isTakingManualShot = false
        manualShotCount = 0
        lastManualScreenshotMs = 0L
        manualMergedLines.clear()
        manualRawPages.clear()
        manualLiveSession = null

        val channel = Channel<ManualShotJob>(Channel.UNLIMITED)
        manualOcrChannel = channel
        manualOcrWorkerJob = serviceScope.launch(Dispatchers.Default) {
            for (job in channel) {
                try {
                    val recognizer = getActiveRecognizer()
                    val ocrOutput = runOcrOnBitmap(job.bitmap, job.cropRect, recognizer)
                    job.bitmap.recycle()

                    if (isManualCaptureMode && prefs.showLiveHighlight && ocrOutput.screenBoxes.isNotEmpty()) {
                        withContext(Dispatchers.Main.immediate) {
                            if (isManualCaptureMode && !isTakingManualShot) {
                                notifyHighlightLines(ocrOutput.screenBoxes, true)
                            }
                        }
                    }

                    val session = manualLiveSession ?: withContext(Dispatchers.IO) {
                        TextExporter.createLiveSession(this@ScannerAccessibilityService).also {
                            manualLiveSession = it
                        }
                    }

                    manualRawPages.add(ocrOutput.text)
                    TextExporter.mergeVerticalPageLines(manualMergedLines, ocrOutput.text)

                    val fullContent = if (prefs.includePageHeaders) {
                        TextExporter.buildTextContent(manualRawPages, includePageHeaders = true)
                    } else {
                        manualMergedLines.joinToString("\n")
                    }

                    withContext(Dispatchers.IO) {
                        session.writeContent(fullContent)
                    }
                } catch (_: Exception) {
                    if (!job.bitmap.isRecycled) job.bitmap.recycle()
                }
            }
        }

        notifyManualState(active = true, shotCount = 0, isSaving = false)
    }

    fun captureManualShot() {
        if (!isManualCaptureMode || isTakingManualShot) return
        isTakingManualShot = true

        serviceScope.launch {
            try {
                if (lastManualScreenshotMs > 0L) {
                    val elapsed = System.currentTimeMillis() - lastManualScreenshotMs
                    val waitNeeded = MIN_SCREENSHOT_INTERVAL_MS - elapsed
                    if (waitNeeded > 0L) {
                        delay(waitNeeded)
                    }
                }
                if (!isManualCaptureMode) return@launch

                lastManualScreenshotMs = System.currentTimeMillis()
                val fullBitmap = captureScreenBitmapWithRetry()
                if (fullBitmap == null) return@launch

                // Crop STRICTLY inside the user's 4 red borders
                val cropRect = prefs.getFixedPixelRegion(fullBitmap.width, fullBitmap.height)
                val croppedBitmap = cropBitmapSafe(fullBitmap, cropRect)
                if (croppedBitmap !== fullBitmap) {
                    fullBitmap.recycle()
                }

                manualShotCount++
                notifyManualState(active = true, shotCount = manualShotCount, isSaving = false)

                val sent = manualOcrChannel?.trySend(ManualShotJob(croppedBitmap, cropRect))?.isSuccess == true
                if (!sent && !croppedBitmap.isRecycled) {
                    croppedBitmap.recycle()
                }
            } finally {
                isTakingManualShot = false
            }
        }
    }

    fun finishManualCaptureMode() {
        if (!isManualCaptureMode) return
        isManualCaptureMode = false

        notifyManualState(active = true, shotCount = manualShotCount, isSaving = true)

        serviceScope.launch {
            var exportResult: ExportResult? = null
            try {
                while (isTakingManualShot) {
                    delay(60L)
                }
                manualOcrChannel?.close()
                manualOcrWorkerJob?.join()

                val session = manualLiveSession
                if (session != null && manualRawPages.isNotEmpty()) {
                    val finalContent = if (prefs.includePageHeaders) {
                        TextExporter.buildTextContent(manualRawPages, includePageHeaders = true)
                    } else {
                        manualMergedLines.joinToString("\n")
                    }
                    withContext(NonCancellable + Dispatchers.IO) {
                        session.writeContent(finalContent)
                    }
                    exportResult = session.toExportResult(
                        pageCount = manualRawPages.size,
                        charCount = finalContent.length
                    )
                } else {
                    withContext(NonCancellable + Dispatchers.IO) {
                        session?.deleteIfEmpty()
                    }
                }
            } finally {
                manualLiveSession = null
                manualOcrChannel = null
                manualOcrWorkerJob = null
                manualMergedLines.clear()
                manualRawPages.clear()
                manualShotCount = 0

                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    notifyHighlightLines(emptyList(), false)
                    notifyOverlayHidden(false)
                    notifyManualState(active = false, shotCount = 0, isSaving = false)
                    notifyFinished(exportResult, "Đã thoát chế độ chụp liên tục & lưu file .txt")
                }
            }
        }
    }

    // =========================================================================
    // SCREEN CAPTURE, OCR, ACCESSIBILITY TEXT & SMOOTH MOUSE-WHEEL GESTURES
    // =========================================================================

    private suspend fun captureScreenBitmapWithRetry(): Bitmap? {
        for (attempt in 0 until 2) {
            notifyOverlayHidden(true)
            delay(OVERLAY_HIDE_DELAY_MS)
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

    private suspend fun runOcrOnBitmap(
        bitmap: Bitmap,
        cropRect: Rect,
        recognizer: TextRecognizer
    ): OcrOutput = suspendCancellableCoroutine { cont ->
        val inputImage = InputImage.fromBitmap(bitmap, 0)
        recognizer.process(inputImage)
            .addOnSuccessListener { visionText ->
                if (cont.isActive) {
                    cont.resume(formatVisionTextWithBoxes(visionText, cropRect))
                }
            }
            .addOnFailureListener {
                if (cont.isActive) {
                    cont.resume(OcrOutput("", emptyList()))
                }
            }
    }

    private fun formatVisionTextWithBoxes(visionText: Text, cropRect: Rect): OcrOutput {
        val sortedLines = visionText.textBlocks
            .flatMap { it.lines }
            .sortedWith(
                compareBy<Text.Line>(
                    { (it.boundingBox?.top ?: 0) / 24 },
                    { it.boundingBox?.left ?: 0 }
                )
            )

        val boxes = mutableListOf<Rect>()
        for (line in sortedLines) {
            val box = line.boundingBox
            if (box != null && !box.isEmpty) {
                boxes.add(
                    Rect(
                        cropRect.left + box.left,
                        cropRect.top + box.top,
                        cropRect.left + box.right,
                        cropRect.top + box.bottom
                    )
                )
            }
        }
        val text = sortedLines.joinToString("\n") { it.text.trim() }.trim()
        return OcrOutput(text, boxes)
    }

    private fun extractAccessibilityText(cropRect: Rect): OcrOutput {
        val root = rootInActiveWindow ?: return OcrOutput("", emptyList())
        val collected = mutableListOf<Pair<Rect, String>>()
        collectNodeText(root, cropRect, collected)

        collected.sortWith(compareBy({ it.first.top / 24 }, { it.first.left }))

        val deduplicated = mutableListOf<String>()
        val boxes = mutableListOf<Rect>()
        for ((bounds, text) in collected) {
            if (deduplicated.lastOrNull() != text) {
                deduplicated.add(text)
                boxes.add(bounds)
            }
        }
        return OcrOutput(deduplicated.joinToString("\n"), boxes)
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

    private suspend fun performSwipe(direction: SwipeDirection, lastOcrDurationMs: Long): Boolean =
        suspendCancellableCoroutine { cont ->
            val (width, height) = getScreenSize()

            val gesture = when (direction) {
                SwipeDirection.RIGHT_TO_LEFT -> {
                    val y = height * 0.50f
                    val path = Path().apply {
                        moveTo(width * 0.82f, y)
                        lineTo(width * 0.18f, y)
                    }
                    val stroke = GestureDescription.StrokeDescription(path, 0L, 320L)
                    GestureDescription.Builder().addStroke(stroke).build()
                }

                SwipeDirection.LEFT_TO_RIGHT -> {
                    val y = height * 0.50f
                    val path = Path().apply {
                        moveTo(width * 0.18f, y)
                        lineTo(width * 0.82f, y)
                    }
                    val stroke = GestureDescription.StrokeDescription(path, 0L, 320L)
                    GestureDescription.Builder().addStroke(stroke).build()
                }

                SwipeDirection.BOTTOM_TO_TOP -> {
                    // Steady mouse-wheel-like controlled drag inside the active scan region!
                    // Speed is directly governed by user's scrollSpeedLevel (1..10) + autoMatchOcrSpeed,
                    // followed by a 120ms brake hold at endY so Android NEVER triggers fling inertia.
                    val region = prefs.getPixelRegion(width, height)
                    val x = region.centerX().toFloat().coerceIn(width * 0.15f, width * 0.85f)
                    val regionH = region.height().toFloat().coerceAtLeast(height * 0.25f)
                    val stepFraction = prefs.getVerticalScrollStepFraction()
                    val dragDurationMs = prefs.getVerticalDragDurationMs(lastOcrDurationMs)

                    val startY = (region.bottom - regionH * 0.12f).coerceIn(height * 0.25f, height * 0.88f)
                    val scrollDist = (regionH * stepFraction).coerceAtLeast(120f)
                    val endY = (startY - scrollDist).coerceAtLeast(height * 0.08f)
                    val actualScrollDelta = endY - startY

                    val dragPath = Path().apply {
                        moveTo(x, startY)
                        lineTo(x, endY)
                    }
                    val holdPath = Path().apply {
                        moveTo(x, endY)
                        lineTo(x, endY)
                    }
                    val dragStroke = GestureDescription.StrokeDescription(dragPath, 0L, dragDurationMs, true)
                    val holdStroke = dragStroke.continueStroke(holdPath, 0L, 120L, false)
                    val dragGesture = GestureDescription.Builder().addStroke(dragStroke).build()
                    val holdGesture = GestureDescription.Builder().addStroke(holdStroke).build()

                    // Glide highlight boxes upward smoothly in exact sync with the finger roll
                    if (prefs.showLiveHighlight) {
                        notifyAnimateHighlightScroll(actualScrollDelta, dragDurationMs)
                    }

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

    private fun notifyProgress(isScanning: Boolean, pageCount: Int, message: String) {
        listeners.forEach { it.onScanProgress(isScanning, pageCount, message) }
    }

    private fun notifyHighlightLines(screenRects: List<Rect>, clipToFrame: Boolean) {
        listeners.forEach { it.onHighlightLines(screenRects, clipToFrame) }
    }

    private fun notifyAnimateHighlightScroll(deltaY: Float, durationMs: Long) {
        listeners.forEach { it.onAnimateHighlightScroll(deltaY, durationMs) }
    }

    private fun notifyManualState(active: Boolean, shotCount: Int, isSaving: Boolean) {
        listeners.forEach { it.onManualCaptureStateChanged(active, shotCount, isSaving) }
    }

    private fun notifyFinished(result: ExportResult?, reason: String) {
        listeners.forEach { it.onScanFinished(result, reason) }
    }

    companion object {
        private const val SIGNATURE_SIZE = 32
        private const val PIXEL_DIFF_TOLERANCE = 8
        private const val END_SIMILARITY_THRESHOLD = 0.985f
        private const val MIN_SCREENSHOT_INTERVAL_MS = 1020L
        private const val OVERLAY_HIDE_DELAY_MS = 220L
        private const val HIGHLIGHT_PREVIEW_MS = 220L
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
