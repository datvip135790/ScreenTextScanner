package com.screentext.scanner.ui

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.screentext.scanner.data.ScannerPrefs

/**
 * Displays a full-screen overlay letting the user drag & resize the fixed scan region
 * over any app, then save or reset to full screen.
 */
class RegionSelectorOverlay(
    private val context: Context,
    private val forManualCapture: Boolean = false,
    private val onSaved: () -> Unit = {},
    private val onDismissed: () -> Unit = {}
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val prefs = ScannerPrefs(context)
    private var rootView: View? = null

    fun show() {
        if (rootView != null) return

        val container = FrameLayout(context)

        val overlayView = RegionOverlayView(context).apply {
            setNormalizedRegion(prefs.getNormalizedRegion())
        }
        container.addView(
            overlayView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val dp = context.resources.displayMetrics.density
        val buttonBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(220, 20, 24, 32))
            val padH = (12 * dp).toInt()
            val padV = (10 * dp).toInt()
            setPadding(padH, padV, padH, padV)
        }

        val btnCancel = createActionButton("Hủy", Color.parseColor("#546E7A")) {
            dismiss()
        }

        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = (4 * dp).toInt()
            marginEnd = (4 * dp).toInt()
        }
        buttonBar.addView(btnCancel, lp)

        if (!forManualCapture) {
            val btnFull = createActionButton("Toàn màn hình", Color.parseColor("#FF8F00")) {
                prefs.useFixedRegion = false
                dismiss()
            }
            buttonBar.addView(btnFull, lp)
        }

        val saveLabel = if (forManualCapture) "Xác nhận khung đỏ" else "Lưu vùng này"
        val saveColor = if (forManualCapture) Color.parseColor("#D32F2F") else Color.parseColor("#00897B")
        val btnSave = createActionButton(saveLabel, saveColor) {
            prefs.setNormalizedRegion(overlayView.getNormalizedRegion())
            prefs.useFixedRegion = true
            dismissInternal(notifyDismissed = false)
            onSaved()
        }
        buttonBar.addView(btnSave, lp)

        val barParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        ).apply {
            bottomMargin = (36 * dp).toInt()
            marginStart = (12 * dp).toInt()
            marginEnd = (12 * dp).toInt()
        }
        container.addView(buttonBar, barParams)

        val windowParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        rootView = container
        windowManager.addView(container, windowParams)
    }

    fun dismiss() {
        dismissInternal(notifyDismissed = true)
    }

    private fun dismissInternal(notifyDismissed: Boolean) {
        val view = rootView ?: return
        rootView = null
        try {
            windowManager.removeView(view)
        } catch (_: Exception) {
        }
        if (notifyDismissed) {
            onDismissed()
        }
    }

    private fun createActionButton(text: String, bgColor: Int, onClick: () -> Unit): Button {
        return Button(context).apply {
            this.text = text
            setTextColor(Color.WHITE)
            setBackgroundColor(bgColor)
            isAllCaps = false
            textSize = 13f
            setOnClickListener { onClick() }
        }
    }
}
