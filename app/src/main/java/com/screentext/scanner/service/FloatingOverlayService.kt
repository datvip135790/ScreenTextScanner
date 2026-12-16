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
    private var lastTapTimeMs: Long = 0L
    private var pendingSingleTapRunnable: Runnable? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        prefs = ScannerPrefs(this)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        startForeground(NOTIFICATION_ID, buildNotification("Logo quét đang bật — chạm để bắt đầu"))
        ScannerAccessibilityService.addListener(this)
        createFloatingBubble()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_OPEN_REGION_SELECTOR) {
            openRegionSelector()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning = false
        ScannerAccessibilityService.removeListener(this)
        regionOverlay?.dismiss()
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

        if (!accessibility.isScanning) {
            // Idle: single tap starts scanning immediately
            val modeMsg = if (prefs.useFixedRegion) {
                "Bắt đầu quét (Vùng cố định) — ấn đúp 2 lần để dừng & lưu file"
            } else {
                "Bắt đầu quét (Toàn màn hình) — ấn đúp 2 lần để dừng & lưu file"
            }
            Toast.makeText(this, modeMsg, Toast.LENGTH_SHORT).show()
            accessibility.startScanning()
            return
        }

        // Scanning or Paused: double-tap stops & saves; single-tap pauses/resumes
        val now = System.currentTimeMillis()
        if (now - lastTapTimeMs <= DOUBLE_TAP_WINDOW_MS) {
            lastTapTimeMs = 0L
            pendingSingleTapRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingSingleTapRunnable = null
            Toast.makeText(this, "Đang dừng & lưu file .txt...", Toast.LENGTH_SHORT).show()
            accessibility.stopScanning("Đã dừng & lưu file")
        } else {
            lastTapTimeMs = now
            val runnable = Runnable {
                pendingSingleTapRunnable = null
                val paused = accessibility.togglePause()
                val msg = if (paused) {
                    "Đã tạm dừng — chạm 1 lần để chạy tiếp, ấn đúp 2 lần để dừng & lưu file"
                } else {
                    "Tiếp tục quét..."
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
            pendingSingleTapRunnable = runnable
            mainHandler.postDelayed(runnable, DOUBLE_TAP_WINDOW_MS)
        }
    }

    private fun toggleQuickMenu() {
        if (quickMenuView != null) {
            dismissQuickMenu()
            return
        }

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

        menu.addView(createMenuRow("📐 Căn chỉnh vùng quét") {
            dismissQuickMenu()
            openRegionSelector()
        })

        val toggleLabel = if (prefs.useFixedRegion) {
            "🔲 Chuyển sang Toàn màn hình"
        } else {
            "🎯 Bật Quét vùng cố định"
        }
        menu.addView(createMenuRow(toggleLabel) {
            prefs.useFixedRegion = !prefs.useFixedRegion
            val msg = if (prefs.useFixedRegion) {
                "Đã bật: ${prefs.getRegionSummary()}"
            } else {
                "Đã chuyển sang quét toàn màn hình"
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            dismissQuickMenu()
        })

        menu.addView(createMenuRow("✖ Ẩn logo nổi") {
            dismissQuickMenu()
            stopSelf()
        })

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

    private fun openRegionSelector() {
        bubbleContainer?.visibility = View.INVISIBLE
        regionOverlay?.dismiss()
        regionOverlay = RegionSelectorOverlay(this) {
            bubbleContainer?.visibility = View.VISIBLE
            regionOverlay = null
        }
        regionOverlay?.show()
    }

    override fun onOverlayVisibilityRequest(hidden: Boolean) {
        mainHandler.post {
            bubbleContainer?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        }
    }

    override fun onScanProgress(isScanning: Boolean, isPaused: Boolean, pageCount: Int, message: String) {
        mainHandler.post {
            if (isScanning) {
                val color = if (isPaused) COLOR_PAUSED else COLOR_SCANNING
                logoCircle?.background = createCircleBackground(color)
                badgeText?.visibility = View.VISIBLE
                badgeText?.text = if (isPaused) "⏸" else pageCount.toString()
            } else {
                logoCircle?.background = createCircleBackground(COLOR_IDLE)
                badgeText?.visibility = View.GONE
            }
            updateNotification(message)
        }
    }

    override fun onScanFinished(result: ExportResult?, reason: String) {
        mainHandler.post {
            val toastText = if (result != null) {
                "$reason\nĐã lưu ${result.pageCount} trang → ${result.publicDisplayPath}"
            } else {
                "$reason (không có nội dung)"
            }
            Toast.makeText(this, toastText, Toast.LENGTH_LONG).show()
            updateNotification(toastText)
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

        private const val DOUBLE_TAP_WINDOW_MS = 450L

        private val COLOR_IDLE = Color.parseColor("#00897B")
        private val COLOR_SCANNING = Color.parseColor("#E53935")
        private val COLOR_PAUSED = Color.parseColor("#FB8C00")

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
    }
}
