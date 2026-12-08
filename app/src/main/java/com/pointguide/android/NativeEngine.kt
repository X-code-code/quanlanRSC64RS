package com.pointguide.android

import android.content.res.AssetManager
import java.nio.ByteBuffer

data class RgbaFrame(
    val data: ByteArray,
    val width: Int,
    val height: Int,
)

object NativeEngine {
    init {
        System.loadLibrary("pointguide_native")
    }

    external fun nativeInit(assetManager: AssetManager, useVulkan: Boolean): Boolean

    external fun nativeClaimUvcVideoDriver(fd: Int, interfaceId: Int): Boolean

    external fun nativeDetectRgba(
        rgba: ByteArray,
        width: Int,
        height: Int,
        confThreshold: Float,
        allowedClasses: IntArray?,
    ): FloatArray

    external fun nativeTrackerStart(
        rgba: ByteArray,
        width: Int,
        height: Int,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
    )

    external fun nativeTrackerUpdate(
        rgba: ByteArray,
        width: Int,
        height: Int,
    ): FloatArray?

    external fun nativeCaptureReference(
        rgba: ByteArray,
        width: Int,
        height: Int,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
    )

    external fun nativeAppearanceMatches(
        rgba: ByteArray,
        width: Int,
        height: Int,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
    ): Boolean

    external fun nativeAppearanceScore(
        rgba: ByteArray,
        width: Int,
        height: Int,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
    ): Float

    external fun nativeYuv420ToRgba(
        yBuf: ByteBuffer,
        yRowStride: Int,
        uBuf: ByteBuffer,
        vBuf: ByteBuffer,
        uvRowStride: Int,
        uvPixelStride: Int,
        width: Int,
        height: Int,
        rotationDeg: Int,
        outRgba: ByteArray,
        sampleStep: Int = 1,
    )

    external fun nativeRelease()

    fun detect(frame: RgbaFrame, confThreshold: Float, allowedClasses: List<String>): List<Detection> {
        val ids = if (allowedClasses.isEmpty()) {
            null
        } else {
            allowedClasses.mapNotNull { name ->
                val idx = CocoClasses.NAMES.indexOf(name)
                if (idx >= 0) idx else null
            }.toIntArray()
        }
        val raw = nativeDetectRgba(frame.data, frame.width, frame.height, confThreshold, ids)
        val out = ArrayList<Detection>(raw.size / 6)
        var i = 0
        while (i + 5 < raw.size) {
            val box = Box(
                raw[i].toDouble(),
                raw[i + 1].toDouble(),
                raw[i + 2].toDouble(),
                raw[i + 3].toDouble(),
            )
            val conf = raw[i + 4].toDouble()
            val clsId = raw[i + 5].toInt()
            val label = CocoClasses.NAMES.getOrElse(clsId) { "object" }
            if (box.valid()) {
                out.add(Detection(box, conf, label, clsId))
            }
            i += 6
        }
        return out
    }
}

class NativeFrameTracker : FrameTrackerBackend<RgbaFrame> {
    override fun start(frame: RgbaFrame, box: Box) {
        NativeEngine.nativeTrackerStart(
            frame.data, frame.width, frame.height,
            box.x1.toFloat(), box.y1.toFloat(), box.x2.toFloat(), box.y2.toFloat(),
        )
    }

    override fun update(frame: RgbaFrame): Box? {
        val res = NativeEngine.nativeTrackerUpdate(frame.data, frame.width, frame.height) ?: return null
        if (res.size < 4) return null
        val box = Box(res[0].toDouble(), res[1].toDouble(), res[2].toDouble(), res[3].toDouble())
        return if (box.valid()) box else null
    }

    override fun captureReference(frame: RgbaFrame, box: Box) {
        NativeEngine.nativeCaptureReference(
            frame.data, frame.width, frame.height,
            box.x1.toFloat(), box.y1.toFloat(), box.x2.toFloat(), box.y2.toFloat(),
        )
    }

    override fun appearanceMatches(frame: RgbaFrame, candidate: Box): Boolean =
        NativeEngine.nativeAppearanceMatches(
            frame.data, frame.width, frame.height,
            candidate.x1.toFloat(), candidate.y1.toFloat(), candidate.x2.toFloat(), candidate.y2.toFloat(),
        )

    override fun appearanceScore(frame: RgbaFrame, candidate: Box): Double =
        NativeEngine.nativeAppearanceScore(
            frame.data, frame.width, frame.height,
            candidate.x1.toFloat(), candidate.y1.toFloat(), candidate.x2.toFloat(), candidate.y2.toFloat(),
        ).toDouble()
}
