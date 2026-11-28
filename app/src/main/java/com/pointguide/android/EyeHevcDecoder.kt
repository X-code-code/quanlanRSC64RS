package com.pointguide.android

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer

internal class EyeHevcDecoder(private val onDecoded: (RgbaFrame, Double) -> Unit) : AutoCloseable {
    private var decoder: MediaCodec? = null
    private val info = MediaCodec.BufferInfo()
    private val sets = mutableMapOf<Int, ByteArray>()
    private var lastDelivered = -100L
    private val startedAt = SystemClock.elapsedRealtime()

    fun submit(mode: EyeUvcStream.Mode, frame: ByteArray) {
        val now = SystemClock.elapsedRealtime()
        if (now - maxOf(startedAt, lastDelivered) >= 7000) throw IOException("已收到眼镜数据，但 7 秒内未解码出图像")
        val codec = decoder ?: configure(mode, frame) ?: return
        drain(codec)
        val deadline = SystemClock.elapsedRealtime() + 500
        var input = codec.dequeueInputBuffer(10000)
        while (input < 0 && SystemClock.elapsedRealtime() < deadline) {
            drain(codec)
            input = codec.dequeueInputBuffer(20000)
        }
        if (input < 0) throw IOException("HEVC 解码器未释放输入缓冲区")
        val buf = checkNotNull(codec.getInputBuffer(input))
        buf.clear()
        check(buf.remaining() >= frame.size) { "眼镜 HEVC 帧超出解码器容量" }
        buf.put(frame)
        codec.queueInputBuffer(input, 0, frame.size, SystemClock.elapsedRealtimeNanos() / 1000, 0)
        drain(codec)
    }

    private fun configure(mode: EyeUvcStream.Mode, frame: ByteArray): MediaCodec? {
        // Ignore warm-up padding and wait for Annex B VPS/SPS/PPS and a random-access picture.
        var start = -1
        var type = -1
        var sync = false
        var i = 0
        while (i + 3 < frame.size) {
            if (frame[i] == 0.toByte() && frame[i + 1] == 0.toByte() && frame[i + 2] == 1.toByte()) {
                val prefix = if (i > 0 && frame[i - 1] == 0.toByte()) i - 1 else i
                if (start >= 0 && type in 32..34) sets[type] = frame.copyOfRange(start, prefix)
                start = prefix
                type = (frame[i + 3].toInt() and 0x7e) ushr 1
                if (type in 16..23) sync = true
                i += 3
            } else i++
        }
        if (start >= 0 && type in 32..34) sets[type] = frame.copyOfRange(start, frame.size)
        if (!sync || sets.size != 3) return null
        val csd = ByteArrayOutputStream()
        for (kind in 32..34) csd.write(sets.getValue(kind))
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, mode.width, mode.height).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(csd.toByteArray()))
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(mode.width * mode.height, frame.size))
        }
        return MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC).also {
            decoder = it
            it.configure(format, null, null, 0)
            it.start()
        }
    }

    private fun drain(codec: MediaCodec) {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return
            if (index < 0) continue
            try {
                val now = SystemClock.elapsedRealtime()
                if (info.size > 0 && now - lastDelivered >= 60) {
                    val image = checkNotNull(codec.getOutputImage(index)) { "解码器未提供 YUV 图像" }
                    image.use { onDecoded(toRgba(it), now.toDouble()) }
                    lastDelivered = now
                }
            } finally {
                codec.releaseOutputBuffer(index, false)
            }
        }
    }

    private fun toRgba(image: Image): RgbaFrame {
        val crop = image.cropRect
        val w = crop.width()
        val h = crop.height()
        val step = ((maxOf(w, h) + 799) / 800).coerceAtLeast(1)
        val outW = (w + step - 1) / step
        val outH = (h + step - 1) / step
        val (y, u, v) = image.planes
        fun plane(p: Image.Plane, chroma: Boolean): ByteBuffer {
            val div = if (chroma) 2 else 1
            val buf = p.buffer.duplicate()
            buf.position(buf.position() + (crop.top / div) * p.rowStride + (crop.left / div) * p.pixelStride)
            return buf.slice()
        }
        val rgba = ByteArray(outW * outH * 4)
        NativeEngine.nativeYuv420ToRgba(plane(y, false), y.rowStride, plane(u, true), plane(v, true),
            u.rowStride, u.pixelStride, w, h, 0, rgba, step)
        return RgbaFrame(rgba, outW, outH)
    }

    fun resync() {
        decoder?.release()
        decoder = null
    }

    override fun close() = resync()
}
