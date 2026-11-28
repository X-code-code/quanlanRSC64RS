package com.pointguide.android

import kotlin.math.hypot
import kotlin.math.max

interface FrameTrackerBackend<F> {
    fun start(frame: F, box: Box)
    fun update(frame: F): Box?
    fun captureReference(frame: F, box: Box) {}
    fun appearanceMatches(frame: F, candidate: Box): Boolean = true
}

class TargetLocker<F>(
    private val graceMs: Double = 500.0,
    private val trackerFactory: () -> FrameTrackerBackend<F>,
) {
    private var tracker: FrameTrackerBackend<F>? = null
    private var anchor: Box? = null
    private var label: String = ""
    private var manual: Boolean = false
    private var ambiguous: Boolean = false
    private var requiresSelection: Boolean = false
    private var lastDetectionMs: Double = Double.NEGATIVE_INFINITY
    private var lastUpdateMs: Double? = null
    private var lastFrame: F? = null
    private var lockedAtMs: Double? = null
    private var lastManualTrackMs: Double = Double.NEGATIVE_INFINITY
    private var referenceArea: Double? = null
    private var recoveryBox: Box? = null
    private var recoveryCount: Int = 0
    private var recoveryMs: Double = Double.NEGATIVE_INFINITY
    private var lostSinceMs: Double? = null
    var singleClassFilter: Boolean = false
    var equivalentLabels: Set<String> = emptySet()

    private fun labelsCompatible(a: String, b: String): Boolean {
        if (a == b) return true
        if (equivalentLabels.isNotEmpty() && a in equivalentLabels && b in equivalentLabels) return true
        return a in CONTAINER_EQUIVALENT_LABELS && b in CONTAINER_EQUIVALENT_LABELS
    }

    fun isLocked(): Boolean = anchor != null

    fun isManualLocked(): Boolean = anchor != null && manual

    fun reset() {
        tracker = null
        anchor = null
        label = ""
        manual = false
        ambiguous = false
        requiresSelection = false
        lastDetectionMs = Double.NEGATIVE_INFINITY
        lastUpdateMs = null
        lastFrame = null
        lockedAtMs = null
        lastManualTrackMs = Double.NEGATIVE_INFINITY
        referenceArea = null
        lostSinceMs = null
        clearRecovery()
    }

    private fun clearRecovery() {
        recoveryBox = null
        recoveryCount = 0
        recoveryMs = Double.NEGATIVE_INFINITY
    }

    fun lock(frame: F?, box: Box, nowMs: Double, label: String = "manual", manual: Boolean = true) {
        require(box.valid()) { "目标框必须位于画面内，且具有非零面积" }
        tracker = null
        if (manual && frame != null) {
            val t = trackerFactory()
            t.start(frame, box)
            tracker = t
        }
        anchor = box
        this.label = label
        this.manual = manual
        requiresSelection = false
        lastDetectionMs = nowMs
        lastUpdateMs = nowMs
        lastFrame = frame
        lockedAtMs = if (manual) nowMs else null
        lastManualTrackMs = if (manual) nowMs else Double.NEGATIVE_INFINITY
        referenceArea = box.area
        if (frame != null && !manual) {
            val refTracker = trackerFactory()
            refTracker.captureReference(frame, box)
            tracker = null
            referenceHolder = refTracker
        } else {
            referenceHolder = null
        }
        clearRecovery()
    }

    private var referenceHolder: FrameTrackerBackend<F>? = null

    private fun recover(frame: F?, candidates: List<Detection>, nowMs: Double): TargetResult? {
        val refArea = referenceArea ?: return null
        val sameClass = candidates.filter { labelsCompatible(it.label, label) }
        if (frame == null || sameClass.size != 1 || nowMs - lastDetectionMs > 8000.0) {
            clearRecovery()
            return null
        }
        val cand = sameClass[0]
        val areaRatio = cand.box.area / refArea
        val minConf = if (singleClassFilter) 0.22 else 0.30
        if (cand.confidence < minConf || areaRatio < 0.25 || areaRatio > 3.0) {
            clearRecovery()
            return null
        }
        val holder = referenceHolder
        if (holder != null && !holder.appearanceMatches(frame, cand.box)) {
            clearRecovery()
            return null
        }
        val prev = recoveryBox
        val consistent = prev != null && nowMs - recoveryMs <= 700.0 && (
            prev.iou(cand.box) >= 0.5 ||
                hypot(prev.centerX - cand.box.centerX, prev.centerY - cand.box.centerY) <= 0.04
            )
        recoveryCount = if (consistent) recoveryCount + 1 else 1
        recoveryBox = cand.box
        recoveryMs = nowMs
        if (recoveryCount < 3) return null
        lock(frame, cand.box, nowMs, cand.label, manual = false)
        return TargetResult("tracking", cand.box, cand.label, cand.confidence, "model_reacquired")
    }

    fun update(frame: F?, detections: List<Detection>?, nowMs: Double): TargetResult {
        if (lastUpdateMs != null && nowMs < lastUpdateMs!!) {
            reset()
        }
        lastUpdateMs = nowMs
        val candidates = (detections ?: emptyList()).filter { it.box.valid() }

        if (anchor == null) {
            if (detections != null) {
                ambiguous = candidates.size > 1
                requiresSelection = requiresSelection || ambiguous
            }
            if (requiresSelection) {
                return TargetResult("ambiguous")
            }
            if (candidates.size != 1) {
                return TargetResult(if (ambiguous) "ambiguous" else "searching")
            }
            val cand = candidates[0]
            lock(frame, cand.box, nowMs, cand.label, manual = false)
            return TargetResult("tracking", cand.box, cand.label, cand.confidence, "model")
        }

        if (manual) {
            if (lockedAtMs != null && frame === lastFrame && nowMs == lockedAtMs) {
                lockedAtMs = null
                return TargetResult("tracking", anchor, label, null, "manual")
            }
            lockedAtMs = null
            val tracked = if (frame != null) tracker?.update(frame) else null
            if (tracked == null) {
                if (nowMs - lastManualTrackMs <= graceMs) {
                    return TargetResult("tracking", anchor, label, null, "manual_hold")
                }
                tracker = null
                return TargetResult("lost", label = label)
            }
            anchor = tracked
            lastManualTrackMs = nowMs
            return TargetResult("tracking", tracked, label, null, "manual")
        }

        if (lastFrame == null && frame != null) {
            lastFrame = frame
        }
        val reference = anchor!!
        var bestScore = Double.NEGATIVE_INFINITY
        var bestCand: Detection? = null

        for (cand in candidates) {
            val overlap = reference.iou(cand.box)
            val dist = hypot(reference.centerX - cand.box.centerX, reference.centerY - cand.box.centerY)
            val ratio = cand.box.area / max(reference.area, 1e-9)
            if (ratio in 0.30..3.2 && (overlap >= 0.10 || dist <= 0.08)) {
                if (!labelsCompatible(cand.label, label)) {
                    continue
                }
                val score = overlap - dist
                if (score > bestScore) {
                    bestScore = score
                    bestCand = cand
                }
            }
        }

        if (bestCand != null) {
            clearRecovery()
            lostSinceMs = null
            anchor = bestCand.box
            label = bestCand.label
            lastDetectionMs = nowMs
            if (frame != null) lastFrame = frame
            tracker = null
            return TargetResult("tracking", bestCand.box, label, bestCand.confidence, "model")
        }

        if (nowMs - lastDetectionMs <= graceMs) {
            if (tracker == null && lastFrame != null) {
                val t = trackerFactory()
                t.start(lastFrame!!, anchor!!)
                tracker = t
            }
            val tracked = if (frame != null) tracker?.update(frame) else anchor
            if (tracked != null) {
                lostSinceMs = null
                anchor = tracked
                if (frame != null) lastFrame = frame
                return TargetResult("tracking", tracked, label, null, "tracker")
            }
            return TargetResult("tracking", anchor, label, null, "hold")
        }

        lostSinceMs = lostSinceMs ?: nowMs
        if (detections != null) {
            val recovered = recover(frame, candidates, nowMs)
            if (recovered != null) {
                lostSinceMs = null
                return recovered
            }
            if (singleClassFilter && candidates.size == 1 && nowMs - (lostSinceMs ?: nowMs) >= 800.0) {
                val cand = candidates[0]
                if (cand.confidence >= 0.22) {
                    lostSinceMs = null
                    lock(frame, cand.box, nowMs, cand.label, manual = false)
                    return TargetResult("tracking", cand.box, cand.label, cand.confidence, "model_reacquired")
                }
            }
        }

        tracker = null
        return TargetResult("lost", label = label)
    }

    companion object {
        private val CONTAINER_EQUIVALENT_LABELS = setOf("cup", "bottle", "wine glass", "bowl", "vase")
    }
}
