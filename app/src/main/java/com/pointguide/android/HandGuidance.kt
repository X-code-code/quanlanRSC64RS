package com.pointguide.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

data class Landmark2D(
    val x: Double,
    val y: Double,
)

data class HandDetection(
    val box: Box,
    val palmX: Double,
    val palmY: Double,
    val confidence: Double,
    val handedness: String = "",
    val landmarks: List<Landmark2D> = emptyList(),
)

data class HandResult(
    val box: Box? = null,
    val palmX: Double? = null,
    val palmY: Double? = null,
    val pointId: String? = null,
    val blinkOn: Boolean = false,
    val aligned: Boolean = false,
    val status: String = "absent",
    val landmarks: List<Landmark2D> = emptyList(),
)

object HandGuidanceEvaluator {
    private const val BLINK_PERIOD_MS = 1000L
    private const val BLINK_ON_MS = 600L

    fun computeLeadAnchor(
        rawX: Double,
        rawY: Double,
        leadOffset: Double,
        preferredTarget: Box?,
    ): Pair<Double, Double> {
        val clampedX = rawX.coerceIn(0.0, 1.0)
        val clampedY = rawY.coerceIn(0.0, 1.0)
        if (leadOffset <= 0.0) return clampedX to clampedY
        if (preferredTarget != null) {
            val dx = preferredTarget.centerX - clampedX
            val dy = preferredTarget.centerY - clampedY
            val dist = hypot(dx, dy)
            if (dist > 1e-4) {
                val step = min(leadOffset, dist)
                return (clampedX + dx / dist * step).coerceIn(0.0, 1.0) to
                    (clampedY + dy / dist * step).coerceIn(0.0, 1.0)
            }
            return clampedX to clampedY
        }
        return clampedX to (clampedY - leadOffset).coerceIn(0.0, 1.0)
    }

    fun isRawAligned(
        handDet: HandDetection,
        handPointId: String?,
        targetBox: Box?,
        targetPointId: String?,
    ): Boolean {
        if (targetBox == null) return false
        val palmInTarget = handDet.palmX in targetBox.x1..targetBox.x2 &&
            handDet.palmY in targetBox.y1..targetBox.y2
        val samePoint = handPointId != null && targetPointId != null && handPointId == targetPointId
        return samePoint || handDet.box.iou(targetBox) >= 0.15 || palmInTarget
    }

    internal fun buildResult(
        handDet: HandDetection,
        handPointId: String?,
        targetPointId: String?,
        aligned: Boolean,
        timestampMs: Double,
    ): HandResult {
        if (aligned) {
            return HandResult(
                box = handDet.box,
                palmX = handDet.palmX,
                palmY = handDet.palmY,
                pointId = targetPointId ?: handPointId,
                blinkOn = true,
                aligned = true,
                status = "aligned",
                landmarks = handDet.landmarks,
            )
        }
        val blinkOn = (max(0L, timestampMs.toLong()) % BLINK_PERIOD_MS) < BLINK_ON_MS
        return HandResult(
            box = handDet.box,
            palmX = handDet.palmX,
            palmY = handDet.palmY,
            pointId = handPointId,
            blinkOn = blinkOn,
            aligned = false,
            status = "approaching",
            landmarks = handDet.landmarks,
        )
    }

    fun evaluate(
        handDet: HandDetection?,
        handPointId: String?,
        targetBox: Box?,
        targetPointId: String?,
        timestampMs: Double,
    ): HandResult {
        if (handDet == null) return HandResult()
        val aligned = isRawAligned(handDet, handPointId, targetBox, targetPointId)
        return buildResult(handDet, handPointId, targetPointId, aligned, timestampMs)
    }
}

class HandAlignmentDebouncer(
    private val enterDwellMs: Double = 160.0,
    private val exitGraceMs: Double = 160.0,
) {
    private var alignedState = false
    private var enterSinceMs: Double? = null
    private var exitSinceMs: Double? = null

    fun reset() {
        alignedState = false
        enterSinceMs = null
        exitSinceMs = null
    }

    fun evaluate(
        handDet: HandDetection?,
        handPointId: String?,
        targetBox: Box?,
        targetPointId: String?,
        timestampMs: Double,
    ): HandResult {
        if (handDet == null) {
            reset()
            return HandResult()
        }
        if (targetBox == null) {
            reset()
            return HandGuidanceEvaluator.buildResult(handDet, handPointId, targetPointId, aligned = false, timestampMs)
        }
        val rawAligned = HandGuidanceEvaluator.isRawAligned(handDet, handPointId, targetBox, targetPointId)
        if (!alignedState) {
            if (rawAligned) {
                val since = enterSinceMs ?: timestampMs.also { enterSinceMs = it }
                if (timestampMs - since >= enterDwellMs) {
                    alignedState = true
                    exitSinceMs = null
                }
            } else {
                enterSinceMs = null
            }
        } else {
            if (!rawAligned) {
                val since = exitSinceMs ?: timestampMs.also { exitSinceMs = it }
                if (timestampMs - since >= exitGraceMs) {
                    alignedState = false
                    enterSinceMs = null
                    exitSinceMs = null
                }
            } else {
                exitSinceMs = null
            }
        }
        return HandGuidanceEvaluator.buildResult(handDet, handPointId, targetPointId, alignedState, timestampMs)
    }
}

class OneEuroScalarFilter(
    private val minCutoff: Double = 1.6,
    private val beta: Double = 0.08,
    private val dCutoff: Double = 1.0,
) {
    private var prevValue: Double = Double.NaN
    private var prevDeriv: Double = 0.0

    fun reset() {
        prevValue = Double.NaN
        prevDeriv = 0.0
    }

    fun filter(value: Double, dtSec: Double): Double {
        if (prevValue.isNaN() || dtSec <= 0.0) {
            prevValue = value
            prevDeriv = 0.0
            return value
        }
        val rawDeriv = (value - prevValue) / dtSec
        val aD = alpha(dCutoff, dtSec)
        val ed = aD * rawDeriv + (1.0 - aD) * prevDeriv
        val cutoff = minCutoff + beta * abs(ed)
        val a = alpha(cutoff, dtSec)
        val filtered = a * value + (1.0 - a) * prevValue
        prevValue = filtered
        prevDeriv = ed
        return filtered
    }

    private fun alpha(cutoff: Double, dtSec: Double): Double {
        val tau = 1.0 / (2.0 * PI * cutoff)
        return 1.0 / (1.0 + tau / dtSec)
    }
}

class HandLandmarkSmoother(
    private val minCutoff: Double = 1.6,
    private val beta: Double = 0.08,
    private val dCutoff: Double = 1.0,
    private val maxRelativeJump: Double = 0.14,
    private val clampedJumpStep: Double = 0.055,
    private val resetGapMs: Double = 500.0,
) {
    private var filtersX: Array<OneEuroScalarFilter>? = null
    private var filtersY: Array<OneEuroScalarFilter>? = null
    private var prevLandmarks: List<Landmark2D>? = null
    private var lastTimestampMs: Double = Double.NEGATIVE_INFINITY

    fun reset() {
        filtersX = null
        filtersY = null
        prevLandmarks = null
        lastTimestampMs = Double.NEGATIVE_INFINITY
    }

    fun smooth(raw: List<Landmark2D>, timestampMs: Double): List<Landmark2D> {
        if (raw.isEmpty()) return emptyList()
        val prev = prevLandmarks
        val dtMs = timestampMs - lastTimestampMs
        if (prev == null || prev.size != raw.size || dtMs <= 0.0 || dtMs > resetGapMs) {
            filtersX = Array(raw.size) { OneEuroScalarFilter(minCutoff, beta, dCutoff) }
            filtersY = Array(raw.size) { OneEuroScalarFilter(minCutoff, beta, dCutoff) }
            val out = raw.mapIndexed { idx, p ->
                val cx = p.x.coerceIn(0.0, 1.0)
                val cy = p.y.coerceIn(0.0, 1.0)
                Landmark2D(
                    filtersX!![idx].filter(cx, 0.0),
                    filtersY!![idx].filter(cy, 0.0),
                )
            }
            prevLandmarks = out
            lastTimestampMs = timestampMs
            return out
        }

        val dtSec = (dtMs / 1000.0).coerceIn(1e-3, 0.5)
        // Estimate overall hand translation using wrist + MCP joints (0, 5, 9, 13, 17) when available.
        val anchorIndices = if (raw.size >= 18) intArrayOf(0, 5, 9, 13, 17) else intArrayOf(0)
        var bulkDx = 0.0
        var bulkDy = 0.0
        for (idx in anchorIndices) {
            bulkDx += raw[idx].x - prev[idx].x
            bulkDy += raw[idx].y - prev[idx].y
        }
        bulkDx /= anchorIndices.size
        bulkDy /= anchorIndices.size

        val fx = filtersX!!
        val fy = filtersY!!
        val out = ArrayList<Landmark2D>(raw.size)
        for (i in raw.indices) {
            val rx = raw[i].x.coerceIn(0.0, 1.0)
            val ry = raw[i].y.coerceIn(0.0, 1.0)
            val expectedX = prev[i].x + bulkDx
            val expectedY = prev[i].y + bulkDy
            val relDx = rx - expectedX
            val relDy = ry - expectedY
            val relDist = hypot(relDx, relDy)
            val clampedX: Double
            val clampedY: Double
            if (relDist > maxRelativeJump) {
                // Suppress single-frame occluded finger spike by limiting step relative to hand motion.
                val scale = clampedJumpStep / relDist
                clampedX = (expectedX + relDx * scale).coerceIn(0.0, 1.0)
                clampedY = (expectedY + relDy * scale).coerceIn(0.0, 1.0)
            } else {
                clampedX = rx
                clampedY = ry
            }
            out.add(
                Landmark2D(
                    fx[i].filter(clampedX, dtSec).coerceIn(0.0, 1.0),
                    fy[i].filter(clampedY, dtSec).coerceIn(0.0, 1.0),
                ),
            )
        }
        prevLandmarks = out
        lastTimestampMs = timestampMs
        return out
    }
}

class HandLockTracker(
    private val missGraceMs: Double = 220.0,
    private val occlusionGraceMs: Double = 360.0,
    private val lockStickyMs: Double = 650.0,
) {
    private var lockedHand: HandDetection? = null
    private var lastSeenMs: Double = Double.NEGATIVE_INFINITY
    private var lastNearTarget: Boolean = false
    private val landmarkSmoother = HandLandmarkSmoother()

    fun reset() {
        lockedHand = null
        lastSeenMs = Double.NEGATIVE_INFINITY
        lastNearTarget = false
        landmarkSmoother.reset()
    }

    fun current(timestampMs: Double): HandDetection? {
        val prev = lockedHand ?: return null
        val grace = if (lastNearTarget) occlusionGraceMs else missGraceMs
        return if (timestampMs - lastSeenMs <= grace) prev else null
    }

    fun update(
        candidates: List<HandDetection>,
        preferredTarget: Box?,
        timestampMs: Double,
    ): HandDetection? {
        if (timestampMs < lastSeenMs) {
            reset()
        }
        val prev = lockedHand

        if (candidates.isEmpty()) {
            val held = current(timestampMs)
            if (held == null) {
                reset()
            }
            return held
        }

        val chosen = if (prev != null && (timestampMs - lastSeenMs <= lockStickyMs)) {
            val best = candidates.maxByOrNull { c ->
                val dPrev = hypot(c.palmX - prev.palmX, c.palmY - prev.palmY)
                val iouPrev = c.box.iou(prev.box)
                val handedBonus = if (prev.handedness.isNotEmpty() && c.handedness == prev.handedness) 0.18 else 0.0
                val targetTerm = if (preferredTarget != null) {
                    0.18 * c.box.iou(preferredTarget) - 0.06 * hypot(c.palmX - preferredTarget.centerX, c.palmY - preferredTarget.centerY)
                } else {
                    0.0
                }
                0.65 * iouPrev - 0.85 * dPrev + handedBonus + targetTerm
            }!!
            val bestJumpDist = hypot(best.palmX - prev.palmX, best.palmY - prev.palmY)
            val bestPrevIou = best.box.iou(prev.box)
            // If locked hand momentarily vanished and only a distant unrelated hand is visible, hold lock briefly.
            if (bestPrevIou == 0.0 && bestJumpDist > 0.32 && (timestampMs - lastSeenMs <= missGraceMs)) {
                return prev
            }
            best
        } else if (preferredTarget != null) {
            candidates.maxByOrNull { c ->
                c.box.iou(preferredTarget) - 0.25 * hypot(c.palmX - preferredTarget.centerX, c.palmY - preferredTarget.centerY)
            }!!
        } else {
            candidates.maxByOrNull { it.box.area }!!
        }

        val smoothedChosen = if (chosen.landmarks.isNotEmpty()) {
            if (prev != null && prev.handedness.isNotEmpty() && chosen.handedness.isNotEmpty() && prev.handedness != chosen.handedness) {
                landmarkSmoother.reset()
            }
            chosen.copy(landmarks = landmarkSmoother.smooth(chosen.landmarks, timestampMs))
        } else {
            chosen
        }
        lockedHand = smoothedChosen
        lastSeenMs = timestampMs
        lastNearTarget = isNearTarget(smoothedChosen, preferredTarget)
        return smoothedChosen
    }

    private fun isNearTarget(hand: HandDetection, target: Box?): Boolean {
        if (target == null) return false
        if (hand.box.iou(target) >= 0.05) return true
        if (hand.palmX in target.x1..target.x2 && hand.palmY in target.y1..target.y2) return true
        return hypot(hand.palmX - target.centerX, hand.palmY - target.centerY) <= 0.16
    }
}

data class PaddedCanvasLayout(
    val canvasW: Int,
    val canvasH: Int,
    val padX: Double,
    val padY: Double,
    val innerW: Double,
    val innerH: Double,
) {
    fun unmapX(px: Double): Double = (((px * canvasW) - padX) / innerW).coerceIn(0.0, 1.0)
    fun unmapY(py: Double): Double = (((py * canvasH) - padY) / innerH).coerceIn(0.0, 1.0)

    companion object {
        fun create(srcW: Int, srcH: Int, maxDim: Int = 320, padFrac: Double = 0.12): PaddedCanvasLayout {
            val safeW = max(1, srcW)
            val safeH = max(1, srcH)
            val scale = min(1.0, maxDim.toDouble() / max(safeW, safeH))
            val canvasW = max(64, (safeW * scale).toInt())
            val canvasH = max(64, (safeH * scale).toInt())
            val denom = 1.0 + 2.0 * max(0.0, padFrac)
            val innerW = max(1.0, canvasW / denom)
            val innerH = max(1.0, canvasH / denom)
            val padX = (canvasW - innerW) * 0.5
            val padY = (canvasH - innerH) * 0.5
            return PaddedCanvasLayout(canvasW, canvasH, padX, padY, innerW, innerH)
        }
    }
}

class MediaPipeHandTracker(context: Context) {
    @Volatile
    var forwardLeadOffset: Double = 0.04
    private val fingerFrontIndices = intArrayOf(3, 4, 7, 8, 11, 12, 15, 16, 19, 20)
    private val tipAnchorIndices = intArrayOf(4, 8, 12)
    private val appContext: Context = context.applicationContext
    private var landmarker: HandLandmarker? = null
    var activeDelegate: String = "NONE"
        private set
    private var lastVideoMs = 0L
    private var workBitmap: Bitmap? = null
    private var workCanvas: Canvas? = null
    private var workLayout: PaddedCanvasLayout? = null
    private val drawPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dstRect = RectF()

    init {
        landmarker = createLandmarker(appContext, Delegate.GPU) ?: createLandmarker(appContext, Delegate.CPU)
    }

    private fun createLandmarker(appCtx: Context, delegate: Delegate): HandLandmarker? {
        return try {
            val base = BaseOptions.builder()
                .setModelAssetPath("hand_landmarker.task")
                .setDelegate(delegate)
                .build()
            val options = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(base)
                .setRunningMode(RunningMode.VIDEO)
                .setNumHands(1)
                .setMinHandDetectionConfidence(0.25f)
                .setMinHandPresenceConfidence(0.25f)
                .setMinTrackingConfidence(0.25f)
                .build()
            HandLandmarker.createFromOptions(appCtx, options).also {
                activeDelegate = delegate.name
                Log.i("PointGuideHand", "HandLandmarker initialized (delegate=${delegate.name}, numHands=1)")
            }
        } catch (t: Throwable) {
            Log.w("PointGuideHand", "HandLandmarker init failed on ${delegate.name}, falling back", t)
            null
        }
    }

    fun detect(bitmap: Bitmap, timestampMs: Long, preferredTarget: Box?): HandDetection? {
        val candidates = detectAll(bitmap, timestampMs, preferredTarget)
        if (candidates.isEmpty()) return null
        if (preferredTarget != null) {
            return candidates.maxByOrNull { c ->
                c.box.iou(preferredTarget) - 0.25 * hypot(c.palmX - preferredTarget.centerX, c.palmY - preferredTarget.centerY)
            }
        }
        return candidates.maxByOrNull { it.box.area }
    }

    fun detectAll(bitmap: Bitmap, timestampMs: Long, preferredTarget: Box?): List<HandDetection> {
        val lm = landmarker ?: return emptyList()
        val ts = max(timestampMs, lastVideoMs + 1L)
        lastVideoMs = ts
        val layout = PaddedCanvasLayout.create(bitmap.width, bitmap.height)
        val bmp = ensureWorkBitmap(layout)
        bmp.eraseColor(Color.BLACK)
        dstRect.set(
            layout.padX.toFloat(),
            layout.padY.toFloat(),
            (layout.padX + layout.innerW).toFloat(),
            (layout.padY + layout.innerH).toFloat(),
        )
        workCanvas?.drawBitmap(bitmap, null, dstRect, drawPaint)

        val result = try {
            val mpImage = BitmapImageBuilder(bmp).build()
            lm.detectForVideo(mpImage, ts)
        } catch (t: Throwable) {
            Log.w("PointGuideHand", "HandLandmarker detectForVideo failed on $activeDelegate", t)
            if (activeDelegate == Delegate.GPU.name) {
                runCatching { landmarker?.close() }
                landmarker = createLandmarker(appContext, Delegate.CPU)
            }
            return emptyList()
        }
        val hands = result.landmarks()
        if (hands.isEmpty()) return emptyList()

        val candidates = ArrayList<HandDetection>(hands.size)
        for (i in hands.indices) {
            val pts = hands[i]
            if (pts.size < 21) continue
            val landmarks = ArrayList<Landmark2D>(21)
            for (k in 0 until 21) {
                val p = pts[k]
                landmarks.add(
                    Landmark2D(
                        layout.unmapX(p.x().toDouble()),
                        layout.unmapY(p.y().toDouble()),
                    ),
                )
            }
            var minX = 1.0
            var minY = 1.0
            var maxX = 0.0
            var maxY = 0.0
            for (idx in fingerFrontIndices) {
                val lp = landmarks[idx]
                minX = min(minX, lp.x)
                minY = min(minY, lp.y)
                maxX = max(maxX, lp.x)
                maxY = max(maxY, lp.y)
            }
            val margin = 0.025
            val box = Box(
                max(0.0, minX - margin),
                max(0.0, minY - margin),
                min(1.0, maxX + margin),
                min(1.0, maxY + margin),
            )
            if (!box.valid()) continue
            var sumX = 0.0
            var sumY = 0.0
            for (idx in tipAnchorIndices) {
                sumX += landmarks[idx].x
                sumY += landmarks[idx].y
            }
            val (tipX, tipY) = HandGuidanceEvaluator.computeLeadAnchor(
                rawX = sumX / tipAnchorIndices.size,
                rawY = sumY / tipAnchorIndices.size,
                leadOffset = forwardLeadOffset,
                preferredTarget = preferredTarget,
            )
            @Suppress("DEPRECATION")
            val handed = result.handednesses()
            val cat = if (i < handed.size && handed[i].isNotEmpty()) handed[i][0] else null
            val score = cat?.score()?.toDouble() ?: 0.9
            val handedName = cat?.categoryName().orEmpty()
            candidates.add(HandDetection(box, tipX, tipY, score, handedName, landmarks))
        }
        return candidates
    }

    private fun ensureWorkBitmap(layout: PaddedCanvasLayout): Bitmap {
        val cur = workBitmap
        val curLayout = workLayout
        if (cur != null && !cur.isRecycled && curLayout != null &&
            curLayout.canvasW == layout.canvasW && curLayout.canvasH == layout.canvasH
        ) {
            return cur
        }
        cur?.recycle()
        val created = Bitmap.createBitmap(layout.canvasW, layout.canvasH, Bitmap.Config.ARGB_8888)
        workBitmap = created
        workCanvas = Canvas(created)
        workLayout = layout
        return created
    }

    fun close() {
        runCatching { landmarker?.close() }
        landmarker = null
        workCanvas = null
        workBitmap?.recycle()
        workBitmap = null
        workLayout = null
    }
}
