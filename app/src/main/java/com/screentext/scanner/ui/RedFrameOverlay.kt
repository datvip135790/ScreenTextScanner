package com.screentext.scanner.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.util.DisplayMetrics
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import com.screentext.scanner.data.ScannerPrefs

/**
 * Non-touchable full-screen overlay drawing:
 * 1. The 4 crisp red borders around the user's fixed scan region (when enabled).
 * 2. Live translucent text-selection highlight boxes ("bôi đen") over every OCR-recognized line,
 *    strictly clipped inside the red frame and capable of smoothly gliding upward in sync with scroll.
 */
class RedFrameOverlay(private val context: Context) {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val prefs = ScannerPrefs(context)
    private var frameView: RedFrameView? = null
    private var scrollAnimator: ValueAnimator? = null

    fun show(showRedBorder: Boolean = true) {
        val existing = frameView
        if (existing != null) {
            existing.showBorder = showRedBorder
            existing.setNormalizedRegion(prefs.getNormalizedRegion())
            existing.visibility = View.VISIBLE
            existing.alpha = 1f
            return
        }

        val view = RedFrameView(context).apply {
            this.showBorder = showRedBorder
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

    fun showHighlights(screenRects: List<Rect>, clipToFrame: Boolean) {
        scrollAnimator?.cancel()
        scrollAnimator = null
        val view = frameView ?: return
        view.setHighlights(screenRects, clipToFrame)
    }

    fun animateHighlightsScroll(deltaY: Float, durationMs: Long) {
        val view = frameView ?: return
        if (!view.hasHighlights()) return
        scrollAnimator?.cancel()
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs.coerceAtLeast(150L)
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                val fraction = anim.animatedValue as Float
                view.setHighlightTransform(
                    offsetY = deltaY * fraction,
                    alphaScale = (1f - fraction * 0.75f).coerceIn(0.15f, 1f)
                )
            }
        }
        scrollAnimator = animator
        animator.start()
    }

    fun clearHighlights() {
        scrollAnimator?.cancel()
        scrollAnimator = null
        frameView?.clearHighlights()
    }

    fun setHiddenForCapture(hidden: Boolean) {
        if (hidden) {
            scrollAnimator?.cancel()
            scrollAnimator = null
        }
        frameView?.let { v ->
            if (hidden) {
                v.clearHighlights()
                v.visibility = View.GONE
                v.alpha = 0f
            } else {
                v.visibility = View.VISIBLE
                v.alpha = 1f
            }
        }
    }

    fun dismiss() {
        scrollAnimator?.cancel()
        scrollAnimator = null
        val view = frameView ?: return
        frameView = null
        try {
            windowManager.removeView(view)
        } catch (_: Exception) {
        }
    }

    private class RedFrameView(context: Context) : View(context) {
        var showBorder: Boolean = true
        private var normalizedRect = RectF(0.08f, 0.15f, 0.92f, 0.85f)
        private val strokeWidthPx = 3f * context.resources.displayMetrics.density

        private val highlightRects = mutableListOf<Rect>()
        private var clipHighlightsToFrame: Boolean = true
        private var highlightOffsetY: Float = 0f
        private var highlightAlphaScale: Float = 1f

        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF1744")
            style = Paint.Style.STROKE
            strokeWidth = strokeWidthPx
        }

        private val highlightFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(82, 33, 150, 243) // Classic translucent blue text selection highlight
            style = Paint.Style.FILL
        }

        private val highlightEdgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(140, 25, 118, 210)
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }

        private val drawRectF = RectF()
        private val innerClipRectF = RectF()

        fun setNormalizedRegion(rect: RectF) {
            normalizedRect = RectF(rect)
            invalidate()
        }

        fun setHighlights(rects: List<Rect>, clipToFrame: Boolean) {
            highlightRects.clear()
            highlightRects.addAll(rects)
            clipHighlightsToFrame = clipToFrame
            highlightOffsetY = 0f
            highlightAlphaScale = 1f
            invalidate()
        }

        fun setHighlightTransform(offsetY: Float, alphaScale: Float) {
            highlightOffsetY = offsetY
            highlightAlphaScale = alphaScale
            invalidate()
        }

        fun clearHighlights() {
            if (highlightRects.isNotEmpty()) {
                highlightRects.clear()
                highlightOffsetY = 0f
                highlightAlphaScale = 1f
                invalidate()
            }
        }

        fun hasHighlights(): Boolean = highlightRects.isNotEmpty()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val (screenW, screenH) = getPhysicalScreenSize()
            val loc = IntArray(2)
            getLocationOnScreen(loc)

            val innerLeft = (normalizedRect.left * screenW - loc[0]).coerceAtLeast(0f)
            val innerTop = (normalizedRect.top * screenH - loc[1]).coerceAtLeast(0f)
            val innerRight = (normalizedRect.right * screenW - loc[0]).coerceAtMost(width.toFloat())
            val innerBottom = (normalizedRect.bottom * screenH - loc[1]).coerceAtMost(height.toFloat())

            // 1. Draw translucent text-selection highlight boxes ("bôi đen")
            if (highlightRects.isNotEmpty()) {
                val saveCount = canvas.save()
                if (clipHighlightsToFrame) {
                    innerClipRectF.set(innerLeft, innerTop, innerRight, innerBottom)
                    canvas.clipRect(innerClipRectF)
                }

                highlightFillPaint.alpha = (82 * highlightAlphaScale).toInt().coerceIn(0, 255)
                highlightEdgePaint.alpha = (140 * highlightAlphaScale).toInt().coerceIn(0, 255)

                val pad = 4f
                for (r in highlightRects) {
                    drawRectF.set(
                        r.left - loc[0] - pad,
                        r.top - loc[1] + highlightOffsetY - pad,
                        r.right - loc[0] + pad,
                        r.bottom - loc[1] + highlightOffsetY + pad
                    )
                    canvas.drawRoundRect(drawRectF, 6f, 6f, highlightFillPaint)
                    canvas.drawRoundRect(drawRectF, 6f, 6f, highlightEdgePaint)
                }
                canvas.restoreToCount(saveCount)
            }

            // 2. Draw 4 crisp red borders strictly outside the inner capture region
            if (showBorder) {
                val half = strokeWidthPx / 2f
                val left = (innerLeft - half).coerceAtLeast(half)
                val top = (innerTop - half).coerceAtLeast(half)
                val right = (innerRight + half).coerceAtMost(width - half)
                val bottom = (innerBottom + half).coerceAtMost(height - half)
                canvas.drawRect(left, top, right, bottom, borderPaint)
            }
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
