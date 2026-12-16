package com.screentext.scanner.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.screentext.scanner.MainActivity
import com.screentext.scanner.R
import com.screentext.scanner.data.ExportResult
import com.screentext.scanner.data.ScannerPrefs
import com.screentext.scanner.data.SwipeDirection
import com.screentext.scanner.ui.RedFrameOverlay
import com.screentext.scanner.ui.RegionSelectorOverlay
import kotlin.math.abs

class FloatingOverlayService : Service(), ScannerAccessibilityService.ScanListener {

    private lateinit var windowManager: WindowManager
    private lateinit var prefs: ScannerPrefs
    private val mainHandler = Handler(Looper.getMainLooper())

    private var bubbleContainer: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var logoIcon: ImageView? = null
    private var logoCircle: View? = null
    private var badgeText: TextView? = null
    private var quickMenuView: View? = null
    private var regionOverlay: RegionSelectorOverlay? = null
    private var redFrameOverlay: RedFrameOverlay? = null

    private var isManualModeUi: Boolean = false
    private var isAutoScanUi: Boolean = false

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        prefs = ScannerPrefs(this)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        redFrameOverlay = RedFrameOverlay(this)

        startForeground(NOTIFICATION_ID, buildNotification("Logo quét đang bật — chạm để bắt đầu"))
        ScannerAccessibilityService.addListener(this)
        createFloatingBubble()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_OPEN_REGION_SELECTOR -> openRegionSelector(forManualCapture = false)
            ACTION_START_MANUAL_CAPTURE -> startManualCaptureFlow()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning = false
        ScannerAccessibilityService.removeListener(this)
        regionOverlay?.dismiss()
        redFrameOverlay?.dismiss()
        dismissQuickMenu()
        bubbleContainer?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        bubbleContainer = null
        super.onDestroy()
    }

    private fun createFloatingBubble() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Cần cấp quyền hiển thị trên ứng dụng khác", Toast.LENGTH_LONG).show()
            stopSelf()
            return
        }

        val dp = resources.displayMetrics.density
        val sizePx = (58 * dp).toInt()
        val badgeSizePx = (22 * dp).toInt()

        val root = FrameLayout(this)

        val circle = FrameLayout(this).apply {
            background = createCircleBackground(COLOR_IDLE)
            elevation = 8 * dp
        }
        val icon = ImageView(this).apply {
            setImageResource(R.drawable.ic_scanner_logo)
            val pad = (12 * dp).toInt()
            setPadding(pad, pad, pad, pad)
        }
        circle.addView(
            icon,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val badge = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = createCircleBackground(Color.parseColor("#263238"))
            visibility = View.GONE
        }

        val circleParams = FrameLayout.LayoutParams(sizePx, sizePx).apply {
            topMargin = (6 * dp).toInt()
            marginEnd = (6 * dp).toInt()
        }
        val badgeParams = FrameLayout.LayoutParams(badgeSizePx, badgeSizePx, Gravity.TOP or Gravity.END)

        root.addView(circle, circleParams)
        root.addView(badge, badgeParams)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (16 * dp).toInt()
            y = (220 * dp).toInt()
        }

        attachBubbleTouchListener(root, params)

        bubbleContainer = root
        bubbleParams = params
        logoCircle = circle
        logoIcon = icon
        badgeText = badge

        windowManager.addView(root, params)
    }

    private fun attachBubbleTouchListener(view: View, params: WindowManager.LayoutParams) {
        var initialX = 0
        var initialY = 0
        var touchStartX = 0f
        var touchStartY = 0f
        var moved = false
        var longPressTriggered = false

        val longPressRunnable = Runnable {
            longPressTriggered = true
            val scanner = ScannerAccessibilityService.instance
            if (scanner == null || !scanner.isScanning) {
                toggleQuickMenu()
            }
        }

        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    moved = false
                    longPressTriggered = false
                    mainHandler.postDelayed(longPressRunnable, 550L)
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchStartX).toInt()
                    val dy = (event.rawY - touchStartY).toInt()
                    if (abs(dx) > 12 || abs(dy) > 12) {
                        moved = true
                        mainHandler.removeCallbacks(longPressRunnable)
                        dismissQuickMenu()
                        params.x = initialX + dx
                        params.y = initialY + dy
                        try {
                            windowManager.updateViewLayout(view, params)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (!moved && !longPressTriggered && event.actionMasked == MotionEvent.ACTION_UP) {
                        dismissQuickMenu()
                        onLogoTapped()
                    }
                    true
                }

                else -> false
            }
        }
    }

    private fun onLogoTapped() {
        val accessibility = ScannerAccessibilityService.instance
        if (accessibility == null) {
            Toast.makeText(
                this,
                "Vui lòng bật Dịch vụ Trợ năng cho ScreenTextScanner trong Cài đặt!",
                Toast.LENGTH_LONG
            ).show()
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            return
        }

        // 1. In Manual Continuous Capture Mode: 1 tap = take 1 clean shot inside the red frame
        if (accessibility.isManualCaptureMode) {
            accessibility.captureManualShot()
            return
        }

        // 2. In Auto-Scan Mode: 1 tap when red = STOP immediately & save .txt; 1 tap when green = START
        if (accessibility.isScanning) {
            accessibility.stopScanning("Đã dừng quét & lưu file")
        } else {
            accessibility.startScanning()
        }
    }

    private fun startManualCaptureFlow() {
        val accessibility = ScannerAccessibilityService.instance
        if (accessibility == null) {
            Toast.makeText(
                this,
                "Vui lòng bật Dịch vụ Trợ năng cho ScreenTextScanner trong Cài đặt!",
                Toast.LENGTH_LONG
            ).show()
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            return
        }
        openRegionSelector(forManualCapture = true)
    }

    private fun toggleQuickMenu() {
        if (quickMenuView != null) {
            dismissQuickMenu()
            return
        }

        val accessibility = ScannerAccessibilityService.instance
        val inManualMode = accessibility?.isManualCaptureMode == true

        val dp = resources.displayMetrics.density
        val menu = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.argb(235, 28, 34, 45))
                cornerRadius = 14 * dp
                setStroke((1 * dp).toInt(), Color.parseColor("#37474F"))
            }
            val pad = (10 * dp).toInt()
            setPadding(pad, pad, pad, pad)
        }

        if (inManualMode) {
            menu.addView(createMenuRow("📐 Chỉnh lại khung viền đỏ") {
                dismissQuickMenu()
                openRegionSelector(forManualCapture = true, alreadyInManualMode = true)
            })
            menu.addView(createMenuRow("💾 Thoát & lưu file .txt") {
                dismissQuickMenu()
                accessibility?.finishManualCaptureMode()
            })
        } else {
            menu.addView(createMenuRow("📷 Chế độ chụp liên tục (khung đỏ)") {
                dismissQuickMenu()
                startManualCaptureFlow()
            })

            menu.addView(createMenuRow("📐 Căn chỉnh vùng quét") {
                dismissQuickMenu()
                openRegionSelector(forManualCapture = false)
            })

            val scrollModeLabel = if (prefs.swipeDirection == SwipeDirection.BOTTOM_TO_TOP) {
                "↔️ Chuyển sang Vuốt trang ngang"
            } else {
                "↕️ Chuyển sang Cuộn dọc đều + Bôi đen"
            }
            menu.addView(createMenuRow(scrollModeLabel) {
                prefs.swipeDirection = if (prefs.swipeDirection == SwipeDirection.BOTTOM_TO_TOP) {
                    SwipeDirection.RIGHT_TO_LEFT
                } else {
                    SwipeDirection.BOTTOM_TO_TOP
                }
                dismissQuickMenu()
            })

            val toggleLabel = if (prefs.useFixedRegion) {
                "🔲 Chuyển sang Toàn màn hình"
            } else {
                "🎯 Bật Quét vùng cố định"
            }
            menu.addView(createMenuRow(toggleLabel) {
                prefs.useFixedRegion = !prefs.useFixedRegion
                dismissQuickMenu()
            })

            menu.addView(createMenuRow("✖ Ẩn logo nổi") {
                dismissQuickMenu()
                stopSelf()
            })
        }

        val bParams = bubbleParams
        val menuParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (bParams?.x ?: 32) + (68 * dp).toInt()
            y = bParams?.y ?: 220
        }

        menu.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_OUTSIDE) {
                dismissQuickMenu()
                true
            } else {
                false
            }
        }

        quickMenuView = menu
        windowManager.addView(menu, menuParams)
    }

    private fun createMenuRow(label: String, onClick: () -> Unit): TextView {
        val dp = resources.displayMetrics.density
        return TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding((10 * dp).toInt(), (9 * dp).toInt(), (10 * dp).toInt(), (9 * dp).toInt())
            setOnClickListener { onClick() }
        }
    }

    private fun dismissQuickMenu() {
        quickMenuView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        quickMenuView = null
    }

    private fun openRegionSelector(
        forManualCapture: Boolean,
        alreadyInManualMode: Boolean = false
    ) {
        bubbleContainer?.visibility = View.INVISIBLE
        redFrameOverlay?.setHiddenForCapture(true)
        regionOverlay?.dismiss()

        regionOverlay = RegionSelectorOverlay(
            context = this,
            forManualCapture = forManualCapture,
            onSaved = {
                regionOverlay = null
                bubbleContainer?.visibility = View.VISIBLE
                if (forManualCapture) {
                    redFrameOverlay?.show()
                    redFrameOverlay?.refreshRegion()
                    if (!alreadyInManualMode) {
                        ScannerAccessibilityService.instance?.startManualCaptureMode()
                    }
                }
            },
            onDismissed = {
                regionOverlay = null
                bubbleContainer?.visibility = View.VISIBLE
                if (alreadyInManualMode && isManualModeUi) {
                    redFrameOverlay?.setHiddenForCapture(false)
                }
            }
        )
        regionOverlay?.show()
    }

    override fun onOverlayVisibilityRequest(hidden: Boolean) {
        val applyVisibility = Runnable {
            if (hidden) {
                bubbleContainer?.visibility = View.GONE
                bubbleContainer?.alpha = 0f
                redFrameOverlay?.setHiddenForCapture(true)
            } else {
                bubbleContainer?.visibility = View.VISIBLE
                bubbleContainer?.alpha = if (isManualModeUi) MANUAL_SHUTTER_ALPHA else 1f
                if (isManualModeUi || isAutoScanUi) {
                    redFrameOverlay?.setHiddenForCapture(false)
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyVisibility.run()
        } else {
            mainHandler.post(applyVisibility)
        }
    }

    override fun onScanProgress(isScanning: Boolean, pageCount: Int, message: String) {
        mainHandler.post {
            isAutoScanUi = isScanning
            if (isManualModeUi) return@post
            if (isScanning) {
                if (prefs.useFixedRegion || prefs.showLiveHighlight) {
                    redFrameOverlay?.show(showRedBorder = prefs.useFixedRegion)
                    redFrameOverlay?.refreshRegion()
                }
                logoIcon?.setImageResource(R.drawable.ic_scanner_logo)
                logoCircle?.background = createCircleBackground(COLOR_SCANNING)
                bubbleContainer?.alpha = 1f
                badgeText?.visibility = View.VISIBLE
                badgeText?.text = pageCount.toString()
            } else {
                redFrameOverlay?.dismiss()
                logoIcon?.setImageResource(R.drawable.ic_scanner_logo)
                logoCircle?.background = createCircleBackground(COLOR_IDLE)
                bubbleContainer?.alpha = 1f
                badgeText?.visibility = View.GONE
            }
            updateNotification(message)
        }
    }

    override fun onHighlightLines(screenRects: List<Rect>, clipToFrame: Boolean) {
        val runHighlight = Runnable {
            if (screenRects.isEmpty()) {
                redFrameOverlay?.clearHighlights()
                return@Runnable
            }
            if (isAutoScanUi || isManualModeUi) {
                redFrameOverlay?.show(showRedBorder = isManualModeUi || prefs.useFixedRegion)
                redFrameOverlay?.showHighlights(screenRects, clipToFrame)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runHighlight.run()
        } else {
            mainHandler.post(runHighlight)
        }
    }

    override fun onAnimateHighlightScroll(deltaY: Float, durationMs: Long) {
        val runAnim = Runnable {
            if (isAutoScanUi) {
                redFrameOverlay?.animateHighlightsScroll(deltaY, durationMs)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runAnim.run()
        } else {
            mainHandler.post(runAnim)
        }
    }

    override fun onManualCaptureStateChanged(active: Boolean, shotCount: Int, isSaving: Boolean) {
        mainHandler.post {
            isManualModeUi = active
            if (active) {
                redFrameOverlay?.show()
                redFrameOverlay?.refreshRegion()
                logoIcon?.setImageResource(R.drawable.ic_camera_shutter)
                logoCircle?.background = createCircleBackground(
                    if (isSaving) COLOR_IDLE else COLOR_MANUAL_SHUTTER
                )
                bubbleContainer?.alpha = MANUAL_SHUTTER_ALPHA
                badgeText?.visibility = View.VISIBLE
                badgeText?.text = if (isSaving) "…" else shotCount.toString()
                updateNotification("Chụp liên tục ($shotCount ảnh) — bấm Giảm âm lượng để thoát & lưu .txt")
            } else {
                redFrameOverlay?.dismiss()
                logoIcon?.setImageResource(R.drawable.ic_scanner_logo)
                logoCircle?.background = createCircleBackground(COLOR_IDLE)
                bubbleContainer?.alpha = 1f
                badgeText?.visibility = View.GONE
                updateNotification("Logo quét đang bật — chạm để bắt đầu")
            }
        }
    }

    override fun onScanFinished(result: ExportResult?, reason: String) {
        mainHandler.post {
            val statusText = if (result != null) {
                "Đã lưu ${result.pageCount} trang → ${result.publicDisplayPath}"
            } else {
                "$reason (không có nội dung)"
            }
            updateNotification(statusText)
        }
    }

    private fun createCircleBackground(color: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
            setStroke(3, Color.WHITE)
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val channelId = CHANNEL_ID
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            channelId,
            "Logo quét chữ màn hình",
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)

        val openAppIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_scanner_logo)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(contentText: String) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(contentText))
    }

    companion object {
        private const val CHANNEL_ID = "screen_text_scanner_channel"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_OPEN_REGION_SELECTOR = "com.screentext.scanner.OPEN_REGION_SELECTOR"
        private const val ACTION_START_MANUAL_CAPTURE = "com.screentext.scanner.START_MANUAL_CAPTURE"

        private const val MANUAL_SHUTTER_ALPHA = 0.42f

        private val COLOR_IDLE = Color.parseColor("#00897B")
        private val COLOR_SCANNING = Color.parseColor("#E53935")
        private val COLOR_MANUAL_SHUTTER = Color.parseColor("#37474F")

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, FloatingOverlayService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingOverlayService::class.java))
        }

        fun openRegionSelector(context: Context) {
            val intent = Intent(context, FloatingOverlayService::class.java).apply {
                action = ACTION_OPEN_REGION_SELECTOR
            }
            context.startForegroundService(intent)
        }

        fun startManualCapture(context: Context) {
            val intent = Intent(context, FloatingOverlayService::class.java).apply {
                action = ACTION_START_MANUAL_CAPTURE
            }
            context.startForegroundService(intent)
        }
    }
}
