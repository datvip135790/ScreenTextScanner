package com.screentext.scanner.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Build
import android.util.DisplayMetrics
import android.view.View
import android.view.WindowManager
import com.screentext.scanner.data.ScannerPrefs

/**
 * Non-touchable full-screen overlay drawing 4 crisp red borders around the exact
 * capture region so the user can see which lines are inside the crop frame while
 * freely touching/scrolling the underlying app.
 */
class RedFrameOverlay(private val context: Context) {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val prefs = ScannerPrefs(context)
    private var frameView: RedFrameView? = null

    fun show() {
        val existing = frameView
        if (existing != null) {
            existing.setNormalizedRegion(prefs.getNormalizedRegion())
            existing.visibility = View.VISIBLE
            existing.alpha = 1f
            return
        }

        val view = RedFrameView(context).apply {
            setNormalizedRegion(prefs.getNormalizedRegion())
        }

        val windowParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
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

        frameView = view
        windowManager.addView(view, windowParams)
    }

    fun refreshRegion() {
        frameView?.setNormalizedRegion(prefs.getNormalizedRegion())
    }

    fun setHiddenForCapture(hidden: Boolean) {
        frameView?.let { v ->
            v.visibility = if (hidden) View.GONE else View.VISIBLE
            v.alpha = if (hidden) 0f else 1f
        }
    }

    fun dismiss() {
        val view = frameView ?: return
        frameView = null
        try {
            windowManager.removeView(view)
        } catch (_: Exception) {
        }
    }

    private class RedFrameView(context: Context) : View(context) {
        private var normalizedRect = RectF(0.08f, 0.15f, 0.92f, 0.85f)
        private val strokeWidthPx = 3f * context.resources.displayMetrics.density

        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF1744")
            style = Paint.Style.STROKE
            strokeWidth = strokeWidthPx
        }

        fun setNormalizedRegion(rect: RectF) {
            normalizedRect = RectF(rect)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val (screenW, screenH) = getPhysicalScreenSize()
            val loc = IntArray(2)
            getLocationOnScreen(loc)

            // Offset outward by half stroke so the inner edge is the exact cropped region
            val half = strokeWidthPx / 2f
            val left = (normalizedRect.left * screenW - loc[0] - half).coerceAtLeast(half)
            val top = (normalizedRect.top * screenH - loc[1] - half).coerceAtLeast(half)
            val right = (normalizedRect.right * screenW - loc[0] + half).coerceAtMost(width - half)
            val bottom = (normalizedRect.bottom * screenH - loc[1] + half).coerceAtMost(height - half)

            canvas.drawRect(left, top, right, bottom, borderPaint)
        }

        private fun getPhysicalScreenSize(): Pair<Float, Float> {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = wm.currentWindowMetrics.bounds
                bounds.width().toFloat() to bounds.height().toFloat()
            } else {
                val dm = DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(dm)
                dm.widthPixels.toFloat() to dm.heightPixels.toFloat()
            }
        }
    }
}
