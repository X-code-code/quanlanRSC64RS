package com.pointguide.android

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

class PointMapper(private val config: GuideConfig) {
    private var active: String? = null
    private var smoothedX: Double? = null
    private var smoothedY: Double? = null
    private var lastMs: Double? = null
    private var pending: String? = null
    private var pendingSince = 0.0

    fun reset() {
        active = null
        smoothedX = null
        smoothedY = null
        lastMs = null
        pending = null
        pendingSince = 0.0
    }

    private fun transformPoint(xIn: Double, yIn: Double, sourceAspect: Double): Pair<Double, Double>? {
        if (!xIn.isFinite() || !yIn.isFinite() || !sourceAspect.isFinite() || sourceAspect <= 0.0) {
            return null
        }
        var x = xIn
        var y = yIn
        if (sourceAspect > config.viewAspect) {
            y = 0.5 + (y - 0.5) * config.viewAspect / sourceAspect
        } else {
            x = 0.5 + (x - 0.5) * sourceAspect / config.viewAspect
        }
        val h = config.homography
        val w = h[2][0] * x + h[2][1] * y + h[2][2]
        if (abs(w) < 1e-9) return null
        val mx = (h[0][0] * x + h[0][1] * y + h[0][2]) / w
        val my = (h[1][0] * x + h[1][1] * y + h[1][2]) / w
        return if (mx.isFinite() && my.isFinite()) mx to my else null
    }

    fun transform(cx: Double, cy: Double, sourceAspect: Double): Pair<Double, Double>? {
        if (!cx.isFinite() || !cy.isFinite() || cx < 0.0 || cx > 1.0 || cy < 0.0 || cy > 1.0) {
            return null
        }
        val mapped = transformPoint(cx, cy, sourceAspect) ?: return null
        return if (mapped.first in 0.0..1.0 && mapped.second in 0.0..1.0) mapped else null
    }

    fun transformBox(box: Box?, sourceAspect: Double): Box? {
        if (box == null || !box.valid()) return null
        val corners = listOf(
            transformPoint(box.x1, box.y1, sourceAspect),
            transformPoint(box.x1, box.y2, sourceAspect),
            transformPoint(box.x2, box.y1, sourceAspect),
            transformPoint(box.x2, box.y2, sourceAspect),
        )
        if (corners.any { it == null }) return null
        val nonNull = corners.filterNotNull()
        return Box(
            x1 = nonNull.minOf { it.first },
            y1 = nonNull.minOf { it.second },
            x2 = nonNull.maxOf { it.first },
            y2 = nonNull.maxOf { it.second },
        )
    }

    fun resolveBoxHit(
        center: Pair<Double, Double>?,
        sourceAspect: Double,
        box: Box? = null,
    ): Triple<String?, Double?, Pair<Double, Double>?> {
        val rawCenter = center ?: box?.let { it.centerX to it.centerY }
        val mapped = rawCenter?.let { transform(it.first, it.second, sourceAspect) }
            ?: return Triple(null, null, null)
        val enabledPoints = config.points.filter { it.enabled && it.brightness > 0.0 }
        if (enabledPoints.isEmpty()) {
            return Triple(null, null, mapped)
        }
        val distances = enabledPoints.associate { p ->
            p.id to hypot((p.x - mapped.first) * config.viewAspect, p.y - mapped.second)
        }
        val mappedBox = transformBox(box, sourceAspect)
        val hits = enabledPoints.filter { p ->
            val d = distances.getValue(p.id)
            d <= config.maxDistance || (mappedBox != null &&
                p.x >= mappedBox.x1 && p.x <= mappedBox.x2 &&
                p.y >= mappedBox.y1 && p.y <= mappedBox.y2)
        }.map { it.id }
        if (hits.isEmpty()) {
            val nearestId = distances.minByOrNull { it.value }!!.key
            return Triple(null, distances[nearestId], mapped)
        }
        val bestHit = hits.minByOrNull { distances.getValue(it) }!!
        return Triple(bestHit, distances[bestHit], mapped)
    }

    fun update(center: Pair<Double, Double>?, nowMs: Double, sourceAspect: Double, box: Box? = null): GuideResult {
        val rawCenter = center ?: box?.let { it.centerX to it.centerY }
        val mapped = rawCenter?.let { transform(it.first, it.second, sourceAspect) }
        if (mapped == null) {
            reset()
            return GuideResult(reason = if (rawCenter == null) "no_target" else "outside_view")
        }
        if (lastMs != null && nowMs < lastMs!!) {
            reset()
        }
        if (config.activationMode == "regions") {
            smoothedX = mapped.first
            smoothedY = mapped.second
            lastMs = nowMs
            pending = null

            val enabledPoints = config.points.filter { it.enabled && it.brightness > 0.0 }
            if (enabledPoints.isEmpty()) {
                active = null
                return GuideResult(centerX = mapped.first, centerY = mapped.second, reason = "no_enabled_points")
            }
            val distances = enabledPoints.associate { p ->
                p.id to hypot((p.x - mapped.first) * config.viewAspect, p.y - mapped.second)
            }
            val mappedBox = transformBox(box, sourceAspect)
            val hits = enabledPoints.filter { p ->
                val d = distances.getValue(p.id)
                d <= config.maxDistance || (mappedBox != null &&
                    p.x >= mappedBox.x1 && p.x <= mappedBox.x2 &&
                    p.y >= mappedBox.y1 && p.y <= mappedBox.y2)
            }.map { it.id }

            val nearestId = distances.minByOrNull { it.value }!!.key
            if (hits.isEmpty()) {
                active = null
                return GuideResult(
                    centerX = mapped.first,
                    centerY = mapped.second,
                    distance = distances[nearestId],
                    reason = "outside_coverage",
                )
            }
            val bestHit = hits.minByOrNull { distances.getValue(it) }!!
            val chosen = if (active != null && active in hits &&
                distances.getValue(active!!) <= distances.getValue(bestHit) + 1e-9
            ) {
                active!!
            } else {
                bestHit
            }
            active = chosen
            return GuideResult(chosen, mapped.first, mapped.second, distances[chosen], "active")
        }

        val elapsed = max(0.0, nowMs - (lastMs ?: nowMs))
        if (smoothedX == null || smoothedY == null || config.smoothingMs <= 0.0) {
            smoothedX = mapped.first
            smoothedY = mapped.second
        } else {
            val alpha = 1.0 - exp(-elapsed / config.smoothingMs)
            smoothedX = smoothedX!! + alpha * (mapped.first - smoothedX!!)
            smoothedY = smoothedY!! + alpha * (mapped.second - smoothedY!!)
        }
        lastMs = nowMs
        val sx = smoothedX!!
        val sy = smoothedY!!

        val enabledPoints = config.points.filter { it.enabled && it.brightness > 0.0 }
        if (enabledPoints.isEmpty()) {
            active = null
            pending = null
            return GuideResult(centerX = sx, centerY = sy, reason = "no_enabled_points")
        }
        val distances = enabledPoints.associate { p ->
            p.id to hypot((p.x - sx) * config.viewAspect, p.y - sy)
        }
        val nearestId = distances.minByOrNull { it.value }!!.key
        val nearestDist = distances.getValue(nearestId)
        if (nearestDist > config.maxDistance) {
            active = null
            pending = null
            return GuideResult(centerX = sx, centerY = sy, distance = nearestDist, reason = "outside_coverage")
        }
        val curActive = active
        if (curActive == null || curActive !in distances || distances.getValue(curActive) > config.maxDistance) {
            active = nearestId
            pending = null
        } else if (nearestId == curActive || distances.getValue(curActive) - nearestDist < config.switchMargin) {
            pending = null
        } else {
            if (pending != nearestId) {
                pending = nearestId
                pendingSince = nowMs
            }
            if (nowMs - pendingSince >= config.switchDwellMs) {
                active = nearestId
                pending = null
            }
        }
        return GuideResult(active, sx, sy, distances[active], "active")
    }
}
