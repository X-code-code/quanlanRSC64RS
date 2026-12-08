package com.pointguide.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.max
import kotlin.math.min

class OverlayPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var roiMode: Boolean = false
        set(value) {
            field = value
            dragStart = null
            dragEnd = null
            invalidate()
        }

    var onDetectionTapped: ((Detection) -> Unit)? = null
    var onRoiSelected: ((Box) -> Unit)? = null

    private var snapshot: UiSnapshot? = null
    private val imageRect = RectF()
    private var dragStart: Pair<Float, Float>? = null
    private var dragEnd: Pair<Float, Float>? = null

    private val candidatePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E1B45A")
        style = Paint.Style.STROKE
        strokeWidth = 3f
        pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
    }
    private val candidateTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F5D488")
        textSize = 28f
        isFakeBoldText = true
    }
    private val lockedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#5FF5A0")
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val tagBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC183426")
        style = Paint.Style.FILL
    }
    private val tagTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#5FF5A0")
        textSize = 30f
        isFakeBoldText = true
    }
    private val handBonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFD84D")
        style = Paint.Style.STROKE
        strokeWidth = 4.5f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val handJointFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFF6C4")
        style = Paint.Style.FILL
    }
    private val handJointStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC3A2E00")
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val handAnchorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFE838")
        style = Paint.Style.FILL
    }
    private val handGuideLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFDC50")
        style = Paint.Style.STROKE
        strokeWidth = 3f
        pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
    }
    private val handAlignedBonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4CE0D2")
        style = Paint.Style.STROKE
        strokeWidth = 4.5f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val handAlignedJointFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#D6FFF9")
        style = Paint.Style.FILL
    }
    private val handAlignedTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4CE0D2")
        textSize = 26f
        isFakeBoldText = true
    }
    private val dragPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#99A6B2")
        textSize = 24f
        textAlign = Paint.Align.CENTER
    }

    fun setSnapshot(s: UiSnapshot?) {
        snapshot = s
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.BLACK)
        val s = snapshot
        if (s == null || s.bitmap.isRecycled) {
            canvas.drawText("点击“开始”接入 USB-C 或手机相机", width / 2f, height / 2f, hintPaint)
            return
        }

        val scale = min(width.toFloat() / s.width, height.toFloat() / s.height)
        val drawW = s.width * scale
        val drawH = s.height * scale
        val left = (width - drawW) / 2f
        val top = (height - drawH) / 2f
        imageRect.set(left, top, left + drawW, top + drawH)
        canvas.drawBitmap(s.bitmap, null, imageRect, null)

        val lockedBox = s.target.box
        if (lockedBox == null) {
            s.detections.forEachIndexed { idx, det ->
                val r = mapBox(det.box)
                canvas.drawRect(r, candidatePaint)
                canvas.drawText(
                    "${idx + 1} ${CocoClasses.display(det.label)} ${"%.2f".format(det.confidence)}",
                    r.left + 8f,
                    max(imageRect.top + 30f, r.top + 30f),
                    candidateTextPaint,
                )
            }
        }

        if (lockedBox != null) {
            val r = mapBox(lockedBox)
            canvas.drawRect(r, lockedPaint)
            val cx = r.centerX()
            val cy = r.centerY()
            canvas.drawLine(cx - 14f, cy, cx + 14f, cy, lockedPaint)
            canvas.drawLine(cx, cy - 14f, cx, cy + 14f, lockedPaint)

            val label = if (s.target.label.isNotEmpty()) CocoClasses.display(s.target.label) else "目标"
            val score = s.target.confidence?.let { " ${"%.2f".format(it)}" } ?: ""
            val tag = "$label$score"
            val tw = tagTextPaint.measureText(tag) + 16f
            val th = 38f
            val ty = max(imageRect.top + th, r.top)
            canvas.drawRect(r.left, ty - th, r.left + tw, ty, tagBgPaint)
            canvas.drawText(tag, r.left + 8f, ty - 8f, tagTextPaint)
        }

        val hBox = s.hand.box
        val hLandmarks = s.hand.landmarks
        if (hLandmarks.size >= 21) {
            if (!s.hand.aligned && lockedBox != null && s.hand.palmX != null && s.hand.palmY != null) {
                val hx = imageRect.left + (s.hand.palmX * imageRect.width()).toFloat()
                val hy = imageRect.top + (s.hand.palmY * imageRect.height()).toFloat()
                val tr = mapBox(lockedBox)
                canvas.drawLine(hx, hy, tr.centerX(), tr.centerY(), handGuideLinePaint)
                canvas.drawCircle(hx, hy, 6.5f, handAnchorPaint)
                canvas.drawCircle(hx, hy, 6.5f, handJointStrokePaint)
            }
            drawHandSkeleton(canvas, hLandmarks, s.hand.aligned)
            if (s.hand.aligned) {
                val anchorY = hBox?.let { min(imageRect.bottom - 8f, mapBox(it).bottom + 28f) }
                    ?: min(imageRect.bottom - 8f, imageRect.top + (hLandmarks[0].y * imageRect.height()).toFloat() + 28f)
                val anchorX = hBox?.let { mapBox(it).left + 6f }
                    ?: (imageRect.left + (hLandmarks[0].x * imageRect.width()).toFloat())
                canvas.drawText("手部已重合", anchorX, anchorY, handAlignedTextPaint)
            }
        } else if (hBox != null) {
            val hr = mapBox(hBox)
            if (s.hand.aligned) {
                canvas.drawRect(hr, handAlignedBonePaint)
                val ly = min(imageRect.bottom - 8f, hr.bottom + 28f)
                canvas.drawText("手部已重合", hr.left + 6f, ly, handAlignedTextPaint)
            } else {
                if (lockedBox != null && s.hand.palmX != null && s.hand.palmY != null) {
                    val hx = imageRect.left + (s.hand.palmX * imageRect.width()).toFloat()
                    val hy = imageRect.top + (s.hand.palmY * imageRect.height()).toFloat()
                    val tr = mapBox(lockedBox)
                    canvas.drawLine(hx, hy, tr.centerX(), tr.centerY(), handGuideLinePaint)
                    canvas.drawCircle(hx, hy, 6.5f, handAnchorPaint)
                }
                canvas.drawRect(hr, handBonePaint)
            }
        }

        val ds = dragStart
        val de = dragEnd
        if (ds != null && de != null) {
            canvas.drawRect(
                min(ds.first, de.first),
                min(ds.second, de.second),
                max(ds.first, de.first),
                max(ds.second, de.second),
                dragPaint,
            )
        }
    }

    private fun drawHandSkeleton(canvas: Canvas, landmarks: List<Landmark2D>, aligned: Boolean) {
        val bonePaint = if (aligned) handAlignedBonePaint else handBonePaint
        val jointPaint = if (aligned) handAlignedJointFillPaint else handJointFillPaint
        val w = imageRect.width()
        val h = imageRect.height()
        val left = imageRect.left
        val top = imageRect.top

        for (pair in HAND_CONNECTIONS) {
            val a = landmarks[pair[0]]
            val b = landmarks[pair[1]]
            canvas.drawLine(
                left + (a.x * w).toFloat(),
                top + (a.y * h).toFloat(),
                left + (b.x * w).toFloat(),
                top + (b.y * h).toFloat(),
                bonePaint,
            )
        }
        for (i in 0 until 21) {
            val p = landmarks[i]
            val px = left + (p.x * w).toFloat()
            val py = top + (p.y * h).toFloat()
            val r = when (i) {
                4, 8, 12 -> 6.0f
                16, 20 -> 5.0f
                else -> 4.2f
            }
            canvas.drawCircle(px, py, r, jointPaint)
            canvas.drawCircle(px, py, r, handJointStrokePaint)
        }
    }

    private fun mapBox(b: Box): RectF = RectF(
        imageRect.left + (b.x1 * imageRect.width()).toFloat(),
        imageRect.top + (b.y1 * imageRect.height()).toFloat(),
        imageRect.left + (b.x2 * imageRect.width()).toFloat(),
        imageRect.top + (b.y2 * imageRect.height()).toFloat(),
    )

    companion object {
        private val HAND_CONNECTIONS = arrayOf(
            intArrayOf(0, 1), intArrayOf(1, 2), intArrayOf(2, 3), intArrayOf(3, 4),
            intArrayOf(0, 5), intArrayOf(5, 6), intArrayOf(6, 7), intArrayOf(7, 8),
            intArrayOf(5, 9), intArrayOf(9, 10), intArrayOf(10, 11), intArrayOf(11, 12),
            intArrayOf(9, 13), intArrayOf(13, 14), intArrayOf(14, 15), intArrayOf(15, 16),
            intArrayOf(13, 17), intArrayOf(17, 18), intArrayOf(18, 19), intArrayOf(19, 20),
            intArrayOf(0, 17),
        )
    }

    private fun toNormalized(x: Float, y: Float): Pair<Double, Double>? {
        if (imageRect.isEmpty || !imageRect.contains(x, y)) return null
        return ((x - imageRect.left) / imageRect.width()).toDouble() to
            ((y - imageRect.top) / imageRect.height()).toDouble()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (imageRect.isEmpty) return super.onTouchEvent(event)
        val clampedX = event.x.coerceIn(imageRect.left, imageRect.right)
        val clampedY = event.y.coerceIn(imageRect.top, imageRect.bottom)

        if (roiMode) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStart = clampedX to clampedY
                    dragEnd = dragStart
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    dragEnd = clampedX to clampedY
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    val s = dragStart
                    val e = clampedX to clampedY
                    dragStart = null
                    dragEnd = null
                    invalidate()
                    if (s != null) {
                        val n1 = toNormalized(s.first, s.second)
                        val n2 = toNormalized(e.first, e.second)
                        if (n1 != null && n2 != null) {
                            val box = Box(
                                min(n1.first, n2.first), min(n1.second, n2.second),
                                max(n1.first, n2.first), max(n1.second, n2.second),
                            )
                            if (box.valid() && box.x2 - box.x1 >= 0.02 && box.y2 - box.y1 >= 0.02) {
                                onRoiSelected?.invoke(box)
                            }
                        }
                    }
                    return true
                }
            }
        } else if (event.actionMasked == MotionEvent.ACTION_UP) {
            val norm = toNormalized(event.x, event.y) ?: return true
            val dets = snapshot?.detections ?: return true
            val hit = dets.filter {
                norm.first in it.box.x1..it.box.x2 && norm.second in it.box.y1..it.box.y2
            }.minByOrNull { it.box.area }
            if (hit != null) {
                onDetectionTapped?.invoke(hit)
            }
            return true
        }
        return true
    }
}
