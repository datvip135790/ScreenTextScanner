package com.screentext.scanner.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot

/**
 * Interactive full-screen view allowing the user to drag/resize a fixed scan region
 * directly on top of any target Android app.
 */
class RegionOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private enum class DragMode {
        NONE, MOVE, TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT
    }

    private val dimPaint = Paint().apply {
        color = Color.argb(145, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E5FF")
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }

    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E5FF")
        style = Paint.Style.FILL
    }

    private val handleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }

    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 36f
        textAlign = Paint.Align.CENTER
    }

    private var normalizedRect = RectF(0.08f, 0.15f, 0.92f, 0.85f)
    private val pixelRect = RectF()

    private var dragMode = DragMode.NONE
    private var lastTouchX = 0f
    private var lastTouchY = 0f

    private val handleRadius = 22f
    private val touchSlopRadius = 72f
    private val minBoxSizePx = 120f

    fun setNormalizedRegion(rect: RectF) {
        normalizedRect = RectF(rect)
        if (width > 0 && height > 0) {
            syncPixelRectFromNormalized()
            invalidate()
        }
    }

    fun getNormalizedRegion(): RectF {
        if (width <= 0 || height <= 0) return RectF(normalizedRect)
        return RectF(
            (pixelRect.left / width).coerceIn(0f, 0.95f),
            (pixelRect.top / height).coerceIn(0f, 0.95f),
            (pixelRect.right / width).coerceIn(0.05f, 1f),
            (pixelRect.bottom / height).coerceIn(0.05f, 1f)
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        syncPixelRectFromNormalized()
    }

    private fun syncPixelRectFromNormalized() {
        pixelRect.set(
            normalizedRect.left * width,
            normalizedRect.top * height,
            normalizedRect.right * width,
            normalizedRect.bottom * height
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()

        // Dim outside the selected rectangle (4 bands around pixelRect)
        canvas.drawRect(0f, 0f, w, pixelRect.top, dimPaint)
        canvas.drawRect(0f, pixelRect.bottom, w, h, dimPaint)
        canvas.drawRect(0f, pixelRect.top, pixelRect.left, pixelRect.bottom, dimPaint)
        canvas.drawRect(pixelRect.right, pixelRect.top, w, pixelRect.bottom, dimPaint)

        // Highlighted rectangle border
        canvas.drawRect(pixelRect, borderPaint)

        // 4 corner handles
        drawHandle(canvas, pixelRect.left, pixelRect.top)
        drawHandle(canvas, pixelRect.right, pixelRect.top)
        drawHandle(canvas, pixelRect.left, pixelRect.bottom)
        drawHandle(canvas, pixelRect.right, pixelRect.bottom)

        // Live dimension label
        val wPct = ((pixelRect.width() / w) * 100).toInt()
        val hPct = ((pixelRect.height() / h) * 100).toInt()
        val label = "Vùng quét: ${wPct}% × ${hPct}% (kéo góc để chỉnh)"
        val textWidth = labelTextPaint.measureText(label)
        val labelX = pixelRect.centerX().coerceIn(textWidth / 2f + 24f, w - textWidth / 2f - 24f)
        val labelY = if (pixelRect.top > 110f) pixelRect.top - 28f else pixelRect.top + 56f

        canvas.drawRoundRect(
            labelX - textWidth / 2f - 20f,
            labelY - 38f,
            labelX + textWidth / 2f + 20f,
            labelY + 14f,
            16f,
            16f,
            labelBgPaint
        )
        canvas.drawText(label, labelX, labelY, labelTextPaint)
    }

    private fun drawHandle(canvas: Canvas, cx: Float, cy: Float) {
        canvas.drawCircle(cx, cy, handleRadius, handlePaint)
        canvas.drawCircle(cx, cy, handleRadius, handleStrokePaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragMode = detectDragMode(x, y)
                lastTouchX = x
                lastTouchY = y
                return dragMode != DragMode.NONE
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = x - lastTouchX
                val dy = y - lastTouchY
                lastTouchX = x
                lastTouchY = y
                applyDrag(dx, dy)
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragMode = DragMode.NONE
                normalizedRect = getNormalizedRegion()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun detectDragMode(x: Float, y: Float): DragMode {
        if (hypot(x - pixelRect.left, y - pixelRect.top) <= touchSlopRadius) return DragMode.TOP_LEFT
        if (hypot(x - pixelRect.right, y - pixelRect.top) <= touchSlopRadius) return DragMode.TOP_RIGHT
        if (hypot(x - pixelRect.left, y - pixelRect.bottom) <= touchSlopRadius) return DragMode.BOTTOM_LEFT
        if (hypot(x - pixelRect.right, y - pixelRect.bottom) <= touchSlopRadius) return DragMode.BOTTOM_RIGHT
        if (pixelRect.contains(x, y)) return DragMode.MOVE
        return DragMode.NONE
    }

    private fun applyDrag(dx: Float, dy: Float) {
        val w = width.toFloat()
        val h = height.toFloat()

        when (dragMode) {
            DragMode.MOVE -> {
                val clampedDx = dx.coerceIn(-pixelRect.left, w - pixelRect.right)
                val clampedDy = dy.coerceIn(-pixelRect.top, h - pixelRect.bottom)
                pixelRect.offset(clampedDx, clampedDy)
            }

            DragMode.TOP_LEFT -> {
                pixelRect.left = (pixelRect.left + dx).coerceIn(0f, pixelRect.right - minBoxSizePx)
                pixelRect.top = (pixelRect.top + dy).coerceIn(0f, pixelRect.bottom - minBoxSizePx)
            }

            DragMode.TOP_RIGHT -> {
                pixelRect.right = (pixelRect.right + dx).coerceIn(pixelRect.left + minBoxSizePx, w)
                pixelRect.top = (pixelRect.top + dy).coerceIn(0f, pixelRect.bottom - minBoxSizePx)
            }

            DragMode.BOTTOM_LEFT -> {
                pixelRect.left = (pixelRect.left + dx).coerceIn(0f, pixelRect.right - minBoxSizePx)
                pixelRect.bottom = (pixelRect.bottom + dy).coerceIn(pixelRect.top + minBoxSizePx, h)
            }

            DragMode.BOTTOM_RIGHT -> {
                pixelRect.right = (pixelRect.right + dx).coerceIn(pixelRect.left + minBoxSizePx, w)
                pixelRect.bottom = (pixelRect.bottom + dy).coerceIn(pixelRect.top + minBoxSizePx, h)
            }

            DragMode.NONE -> Unit
        }
    }
}
