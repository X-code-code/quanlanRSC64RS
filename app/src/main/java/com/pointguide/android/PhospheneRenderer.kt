package com.pointguide.android

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

class PhospheneRenderer(
    private var config: GuideConfig,
    private val canvasSize: Int = 512,
) {
    private val cache = mutableMapOf<String, Bitmap>()

    init {
        rebuild(config)
    }

    fun rebuild(newConfig: GuideConfig) {
        config = newConfig
        cache.values.forEach { it.recycle() }
        cache.clear()
        val w = canvasSize
        val h = max(1, (canvasSize / config.viewAspect).roundToInt())
        for (p in config.points) {
            if (p.enabled && p.brightness > 0.0) {
                cache[p.id] = buildPointBitmap(p, w, h)
            }
        }
    }

    fun getPointBitmap(pointId: String?): Bitmap? = if (pointId == null) null else cache[pointId]

    fun release() {
        cache.values.forEach { it.recycle() }
        cache.clear()
    }

    private fun buildPointBitmap(point: Phosphene, width: Int, height: Int): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val cx = (point.x * (width - 1)).toFloat()
        val cy = (point.y * (height - 1)).toFloat()
        val rx = max(1.5f, (point.width * width / 2.0).toFloat())
        val ry = max(1.5f, (point.height * height / 2.0).toFloat())
        val blur = max(1.5f, min(rx, ry) * (if (point.shape == "irregular") 0.28f else 0.36f))
        val alpha = (point.brightness * 255.0).roundToInt().coerceIn(0, 255)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(alpha, 255, 255, 255)
            maskFilter = BlurMaskFilter(blur, BlurMaskFilter.Blur.NORMAL)
        }

        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(point.angle.toFloat())

        when (point.shape) {
            "ellipse" -> {
                paint.style = Paint.Style.FILL
                canvas.drawOval(RectF(-rx, -ry, rx, ry), paint)
            }
            "arc" -> {
                paint.style = Paint.Style.STROKE
                paint.strokeCap = Paint.Cap.ROUND
                paint.strokeWidth = max(3f, min(rx, ry) * 0.72f)
                canvas.drawArc(RectF(-rx, -ry, rx, ry), 25f, 260f, false, paint)
            }
            else -> {
                paint.style = Paint.Style.FILL
                val digest = MessageDigest.getInstance("SHA-256").digest(point.id.toByteArray())
                fun ubyte(i: Int) = (digest[i].toInt() and 0xFF) / 255.0
                val a2 = 0.08 + 0.14 * ubyte(0)
                val a3 = 0.10 + 0.16 * ubyte(1)
                val a4 = 0.04 + 0.09 * ubyte(2)
                val a5 = 0.03 + 0.07 * ubyte(3)
                val p2 = ubyte(4) * 2.0 * PI
                val p3 = ubyte(5) * 2.0 * PI
                val p4 = ubyte(6) * 2.0 * PI
                val p5 = ubyte(7) * 2.0 * PI
                val path = Path()
                for (i in 0 until 64) {
                    val theta = (2.0 * PI * i) / 64.0
                    val r = max(
                        0.35,
                        1.0 + a2 * cos(2.0 * theta + p2) + a3 * sin(3.0 * theta + p3) +
                            a4 * cos(4.0 * theta + p4) + a5 * cos(5.0 * theta - p5),
                    )
                    val px = (rx * r * cos(theta)).toFloat()
                    val py = (ry * r * sin(theta)).toFloat()
                    if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
                }
                path.close()
                canvas.drawPath(path, paint)
            }
        }
        canvas.restore()
        return bmp
    }
}
