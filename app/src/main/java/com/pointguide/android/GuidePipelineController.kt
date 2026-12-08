package com.pointguide.android

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

data class UiSnapshot(
    val bitmap: Bitmap,
    val width: Int,
    val height: Int,
    val detections: List<Detection>,
    val target: TargetResult,
    val guide: GuideResult,
    val hand: HandResult,
    val processMs: Double,
    val fps: Double,
    val inferenceRan: Boolean,
)

class GuidePipelineController(
    private val context: Context,
    initialConfig: GuideConfig,
    private val onSnapshot: (UiSnapshot) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "PointGuideInfer").apply { priority = Thread.NORM_PRIORITY + 1 }
    }

    private var config: GuideConfig = initialConfig
    private var mapper: PointMapper = PointMapper(initialConfig)
    private var locker: TargetLocker<RgbaFrame> = TargetLocker<RgbaFrame>(max(1200.0, initialConfig.detectorGraceMs)) { NativeFrameTracker() }
        .also { configureLocker(it, initialConfig.targetClasses) }
    private var handTracker: MediaPipeHandTracker? = null
    private val handLocker = HandLockTracker()
    private val handDebouncer = HandAlignmentDebouncer()
    private var lastDetections: List<Detection> = emptyList()
    private var lastTargetBox: Box? = null
    private var latestFrame: RgbaFrame? = null
    private var frameCounter = 0
    private var lastFrameMs = 0L
    private var smoothedFps = 0.0
    private val busy = AtomicBoolean(false)
    private val bitmapPool = ConcurrentLinkedQueue<Bitmap>()

    @Volatile
    private var handLeadOffset: Double = 0.04

    private fun configureLocker(targetLocker: TargetLocker<RgbaFrame>, classes: List<String>) {
        targetLocker.singleClassFilter = classes.isNotEmpty()
        targetLocker.equivalentLabels = if (classes.size > 1) classes.toSet() else emptySet()
    }

    private fun acquireBitmap(width: Int, height: Int): Bitmap {
        while (true) {
            val recycled = bitmapPool.poll() ?: break
            if (!recycled.isRecycled && recycled.width == width && recycled.height == height) {
                return recycled
            }
            if (!recycled.isRecycled) recycled.recycle()
        }
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    }

    fun returnBitmap(bmp: Bitmap) {
        if (released || bmp.isRecycled || bitmapPool.size >= 3) {
            if (!bmp.isRecycled) bmp.recycle()
            return
        }
        bitmapPool.offer(bmp)
    }

    @Volatile
    private var targetClasses: List<String> = initialConfig.targetClasses

    @Volatile
    private var handGuidanceEnabled: Boolean = initialConfig.handGuidance

    @Volatile
    private var released = false

    private val lock = Any()
    @Volatile private var captureStartNs = 0L
    private var preparedCapture = 0L

    fun invalidateCapture() {
        captureStartNs = SystemClock.elapsedRealtimeNanos()
    }

    fun updateConfig(newConfig: GuideConfig) {
        synchronized(lock) {
            config = newConfig.copy(targetClasses = targetClasses, handGuidance = handGuidanceEnabled)
            mapper = PointMapper(config)
            locker = TargetLocker<RgbaFrame>(max(1200.0, config.detectorGraceMs)) { NativeFrameTracker() }.also {
                configureLocker(it, targetClasses)
            }
            lastDetections = emptyList()
            lastTargetBox = null
            handLocker.reset()
            handDebouncer.reset()
            frameCounter = 0
        }
    }

    fun setHandLeadOffset(offset: Double) {
        val clamped = offset.coerceIn(0.0, 0.15)
        synchronized(lock) {
            handLeadOffset = clamped
            handTracker?.forwardLeadOffset = clamped
        }
    }

    fun setHandGuidance(enabled: Boolean) {
        synchronized(lock) {
            handGuidanceEnabled = enabled
            config = config.copy(handGuidance = enabled)
            if (!enabled) {
                handTracker?.close()
                handTracker = null
                handLocker.reset()
                handDebouncer.reset()
            }
        }
    }

    fun setTargetClasses(classes: List<String>) {
        synchronized(lock) {
            targetClasses = classes
            config = config.copy(targetClasses = classes)
            configureLocker(locker, classes)
            locker.reset()
            mapper.reset()
            handLocker.reset()
            handDebouncer.reset()
            lastDetections = emptyList()
            lastTargetBox = null
            frameCounter = 0
        }
    }

    fun selectManualBox(box: Box) {
        synchronized(lock) {
            val f = latestFrame ?: return
            val nowMs = SystemClock.elapsedRealtime().toDouble()
            locker.lock(f, box, nowMs, label = "manual_roi", manual = true)
            mapper.reset()
            handLocker.reset()
            handDebouncer.reset()
            lastTargetBox = box
        }
    }

    fun selectDetection(det: Detection) {
        synchronized(lock) {
            val f = latestFrame ?: return
            val nowMs = SystemClock.elapsedRealtime().toDouble()
            locker.lock(f, det.box, nowMs, label = det.label, manual = false)
            mapper.reset()
            handLocker.reset()
            handDebouncer.reset()
            lastTargetBox = det.box
        }
    }

    fun clearSelection() {
        synchronized(lock) {
            locker.reset()
            mapper.reset()
            handLocker.reset()
            handDebouncer.reset()
            lastTargetBox = null
        }
    }

    fun submitFrame(frame: RgbaFrame, timestampMs: Double) {
        val capture = captureStartNs
        if (released || timestampMs < capture / 1_000_000.0 || !busy.compareAndSet(false, true)) return
        try {
            executor.execute {
                try {
                    processFrame(frame, timestampMs, capture)
                } finally {
                    busy.set(false)
                }
            }
        } catch (e: RejectedExecutionException) {
            busy.set(false)
            if (!released) throw e
        }
    }

    private fun processFrame(frame: RgbaFrame, timestampMs: Double, capture: Long) {
        val t0 = SystemClock.elapsedRealtimeNanos()
        val snapshot: UiSnapshot
        synchronized(lock) {
            if (released || capture != captureStartNs) return
            if (preparedCapture != capture) {
                locker.reset()
                mapper.reset()
                handLocker.reset()
                handDebouncer.reset()
                lastDetections = emptyList()
                lastTargetBox = null
                handTracker?.close()
                handTracker = null
                frameCounter = 0
                lastFrameMs = 0L
                smoothedFps = 0.0
                preparedCapture = capture
            }
            latestFrame = frame
            val bmp = acquireBitmap(frame.width, frame.height)
            bmp.copyPixelsFromBuffer(ByteBuffer.wrap(frame.data))

            val baseStride = max(5, config.detectionStride)
            val stride = if (locker.isLost()) max(3, baseStride / 2) else baseStride
            val infer = !locker.isManualLocked() && (frameCounter % stride) == 0

            val handDet: HandDetection? = if (config.handGuidance) {
                val runHand = !infer
                if (runHand) {
                    val ht = handTracker ?: runCatching {
                        MediaPipeHandTracker(context).also { it.forwardLeadOffset = handLeadOffset }
                    }.getOrNull().also {
                        handTracker = it
                    }
                    ht?.forwardLeadOffset = handLeadOffset
                    val preferredBox = lastTargetBox ?: lastDetections.firstOrNull()?.box
                    val rawHands = ht?.detectAll(bmp, timestampMs.toLong(), preferredBox).orEmpty()
                    handLocker.update(rawHands, preferredBox, timestampMs)
                } else {
                    handLocker.current(timestampMs)
                }
            } else {
                null
            }

            val conf = when {
                config.targetClasses.isNotEmpty() -> min(0.22f, max(0.19f, config.detectionConfidence.toFloat()))
                locker.isLocked() -> min(0.24f, max(0.20f, config.detectionConfidence.toFloat()))
                else -> min(0.32f, max(0.26f, config.detectionConfidence.toFloat()))
            }
            val fresh = if (infer) {
                NativeEngine.detect(frame, conf, config.targetClasses).filterNot { det ->
                    det.label == "person" ||
                        (handDet != null && config.targetClasses.isEmpty() && det.confidence < 0.65 && det.box.iou(handDet.box) >= 0.30)
                }
            } else {
                null
            }
            if (fresh != null) {
                lastDetections = fresh
            }
            val target = locker.update(frame, fresh, timestampMs)
            lastTargetBox = target.box
            val cx = target.box?.centerX
            val cy = target.box?.centerY
            val center = if (cx != null && cy != null) cx to cy else null
            val sourceAspect = frame.width.toDouble() / frame.height.coerceAtLeast(1).toDouble()
            val guide = mapper.update(center, timestampMs, sourceAspect, target.box)
            frameCounter += 1

            val handRes = if (config.handGuidance) {
                val handPointId = if (handDet != null) {
                    mapper.resolveBoxHit(handDet.palmX to handDet.palmY, sourceAspect, handDet.box).first
                } else {
                    null
                }
                handDebouncer.evaluate(handDet, handPointId, target.box, guide.pointId, timestampMs)
            } else {
                HandResult()
            }

            val nowWallMs = SystemClock.elapsedRealtime()
            if (lastFrameMs > 0L) {
                val dt = (nowWallMs - lastFrameMs).coerceAtLeast(1L)
                val instFps = 1000.0 / dt
                smoothedFps = if (smoothedFps <= 0.0) instFps else 0.8 * smoothedFps + 0.2 * instFps
            }
            lastFrameMs = nowWallMs

            val ms = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000.0
            snapshot = UiSnapshot(
                bitmap = bmp,
                width = frame.width,
                height = frame.height,
                detections = lastDetections,
                target = target,
                guide = guide,
                hand = handRes,
                processMs = ms,
                fps = smoothedFps,
                inferenceRan = infer,
            )
        }
        mainHandler.post {
            if (!released && capture == captureStartNs) onSnapshot(snapshot) else returnBitmap(snapshot.bitmap)
        }
    }

    fun release() {
        released = true
        executor.shutdownNow()
        synchronized(lock) {
            handTracker?.close()
            handTracker = null
            while (true) {
                val b = bitmapPool.poll() ?: break
                if (!b.isRecycled) b.recycle()
            }
        }
    }
}
