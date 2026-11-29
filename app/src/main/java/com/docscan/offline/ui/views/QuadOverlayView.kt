package com.docscan.offline.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import com.docscan.offline.cv.NormalizedQuad

class QuadOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF14B8A6.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x3314B8A6
        style = Paint.Style.FILL
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.FILL
    }

    private val path = Path()
    private var currentQuad: NormalizedQuad? = null

    fun setQuad(quad: NormalizedQuad?) {
        currentQuad = quad
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val quad = currentQuad ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val pts = quad.asList()
        path.reset()
        path.moveTo(pts[0].x * w, pts[0].y * h)
        path.lineTo(pts[1].x * w, pts[1].y * h)
        path.lineTo(pts[2].x * w, pts[2].y * h)
        path.lineTo(pts[3].x * w, pts[3].y * h)
        path.close()

        canvas.drawPath(path, fillPaint)
        canvas.drawPath(path, strokePaint)

        for (pt in pts) {
            canvas.drawCircle(pt.x * w, pt.y * h, 10f, dotPaint)
        }
    }
}
