package com.pointguide.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

class PhospheneOutputView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var showDiagnosticLayout: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private var config: GuideConfig? = null
    private var renderer: PhospheneRenderer? = null
    private var activePointId: String? = null
    private var extraPointId: String? = null
    private var guideReason: String = "no_target"
    private val viewRect = RectF()
    private val extraPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { alpha = 198 }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2A3A44")
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#3B5D66")
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val activeRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6FF3CB")
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val idTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6C8A94")
        textSize = 20f
    }

    fun bind(config: GuideConfig, renderer: PhospheneRenderer) {
        this.config = config
        this.renderer = renderer
        invalidate()
    }

    fun updateGuide(guide: GuideResult, handPointId: String? = null) {
        if (activePointId != guide.pointId || extraPointId != handPointId || guideReason != guide.reason) {
            activePointId = guide.pointId
            extraPointId = handPointId
            guideReason = guide.reason
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.BLACK)
        val cfg = config ?: return
        val aspect = cfg.viewAspect.toFloat().coerceAtLeast(0.2f)
        val drawW = min(width.toFloat(), height * aspect)
        val drawH = min(height.toFloat(), width / aspect)
        val left = (width - drawW) / 2f
        val top = (height - drawH) / 2f
        viewRect.set(left, top, left + drawW, top + drawH)

        val bmp = renderer?.getPointBitmap(activePointId)
        if (bmp != null && !bmp.isRecycled) {
            canvas.drawBitmap(bmp, null, viewRect, null)
        }
        val handId = extraPointId
        if (handId != null && handId != activePointId) {
            val extraBmp = renderer?.getPointBitmap(handId)
            if (extraBmp != null && !extraBmp.isRecycled) {
                canvas.drawBitmap(extraBmp, null, viewRect, extraPaint)
            }
        }

        if (showDiagnosticLayout) {
            canvas.drawRect(viewRect, borderPaint)
            val radius = (cfg.maxDistance * viewRect.height()).toFloat()
            for (p in cfg.points) {
                val px = viewRect.left + (p.x * viewRect.width()).toFloat()
                val py = viewRect.top + (p.y * viewRect.height()).toFloat()
                val isLit = p.id == activePointId
                canvas.drawCircle(px, py, radius, if (isLit) activeRingPaint else ringPaint)
                canvas.drawText(p.id, px + 6f, py - 6f, idTextPaint)
            }
        }
    }
}
