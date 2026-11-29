package com.docscan.offline.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.docscan.offline.cv.NormPoint
import com.docscan.offline.cv.NormalizedQuad
import kotlin.math.hypot
import kotlin.math.min

/**
 * Interactive 4-corner crop overlay mapped to the displayed image rectangle.
 */
class CropQuadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF14B8A6.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }

    private val shadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66000000
        style = Paint.Style.FILL
    }

    private val handleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF0F766E.toInt()
        style = Paint.Style.FILL
    }

    private val handleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }

    private val imageRect = RectF()
    private var imgWidth = 1
    private var imgHeight = 1
    private val corners = mutableListOf(
        PointF(0.1f, 0.1f),
        PointF(0.9f, 0.1f),
        PointF(0.9f, 0.9f),
        PointF(0.1f, 0.9f)
    )
    private var activeIndex = -1
    private val path = Path()

    fun setImageDimensions(width: Int, height: Int) {
        imgWidth = width.coerceAtLeast(1)
        imgHeight = height.coerceAtLeast(1)
        computeImageRect()
        invalidate()
    }

    fun setQuad(quad: NormalizedQuad) {
        corners[0] = PointF(quad.topLeft.x, quad.topLeft.y)
        corners[1] = PointF(quad.topRight.x, quad.topRight.y)
        corners[2] = PointF(quad.bottomRight.x, quad.bottomRight.y)
        corners[3] = PointF(quad.bottomLeft.x, quad.bottomLeft.y)
        invalidate()
    }

    fun getQuad(): NormalizedQuad = NormalizedQuad(
        topLeft = NormPoint(corners[0].x, corners[0].y),
        topRight = NormPoint(corners[1].x, corners[1].y),
        bottomRight = NormPoint(corners[2].x, corners[2].y),
        bottomLeft = NormPoint(corners[3].x, corners[3].y)
    )

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        computeImageRect()
    }

    private fun computeImageRect() {
        if (width <= 0 || height <= 0) return
        val scale = min(width.toFloat() / imgWidth, height.toFloat() / imgHeight)
        val drawnW = imgWidth * scale
        val drawnH = imgHeight * scale
        val left = (width - drawnW) / 2f
        val top = (height - drawnH) / 2f
        imageRect.set(left, top, left + drawnW, top + drawnH)
    }

    private fun toViewPoint(norm: PointF): PointF = PointF(
        imageRect.left + norm.x * imageRect.width(),
        imageRect.top + norm.y * imageRect.height()
    )

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (imageRect.isEmpty) return

        val viewPts = corners.map { toViewPoint(it) }
        path.reset()
        path.moveTo(viewPts[0].x, viewPts[0].y)
        path.lineTo(viewPts[1].x, viewPts[1].y)
        path.lineTo(viewPts[2].x, viewPts[2].y)
        path.lineTo(viewPts[3].x, viewPts[3].y)
        path.close()

        canvas.drawPath(path, linePaint)
        for (pt in viewPts) {
            canvas.drawCircle(pt.x, pt.y, 20f, handleFillPaint)
            canvas.drawCircle(pt.x, pt.y, 20f, handleStrokePaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (imageRect.isEmpty) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val viewPts = corners.map { toViewPoint(it) }
                var bestIdx = -1
                var bestDist = 90f
                viewPts.forEachIndexed { idx, pt ->
                    val d = hypot(event.x - pt.x, event.y - pt.y)
                    if (d < bestDist) {
                        bestDist = d
                        bestIdx = idx
                    }
                }
                activeIndex = bestIdx
                return activeIndex >= 0
            }

            MotionEvent.ACTION_MOVE -> {
                if (activeIndex >= 0) {
                    val nx = ((event.x - imageRect.left) / imageRect.width()).coerceIn(0f, 1f)
                    val ny = ((event.y - imageRect.top) / imageRect.height()).coerceIn(0f, 1f)
                    corners[activeIndex] = PointF(nx, ny)
                    invalidate()
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                activeIndex = -1
            }
        }
        return super.onTouchEvent(event)
    }
}
