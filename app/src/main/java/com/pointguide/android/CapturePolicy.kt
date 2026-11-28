package com.pointguide.android

import kotlin.math.abs

data class CameraMode(val type: Int, val width: Int, val height: Int, val fps: Int)

object CapturePolicy {
    /**
     * Reused from First-Person View Capture: prioritize >= targetFps, prefer 720p (or 640x480),
     * and prefer MJPEG (type == 7) to keep USB-C UVC bandwidth smooth on Redmi 14C.
     */
    fun chooseMode(modes: List<CameraMode>, targetFps: Int = 15): CameraMode? {
        val supported = modes.filter {
            it.width in 320..1920 && it.height in 240..1920 && it.fps in 5..60
        }
        val candidates = supported.filter { it.fps in targetFps..35 }.ifEmpty {
            supported.filter { it.fps >= targetFps }.ifEmpty {
                val fastest = supported.maxOfOrNull { it.fps }
                supported.filter { it.fps == fastest }
            }
        }
        return candidates.minWithOrNull(
            compareBy<CameraMode>(
                { abs(it.width * it.height - 640 * 480) },
                { if (it.type == 7) 0 else 1 },
                { abs(it.fps - 30) },
                { it.fps },
            )
        )
    }
}
