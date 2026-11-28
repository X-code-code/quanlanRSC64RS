package com.pointguide.android

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** The One Pro exposes the Eye as a UVC frame-based HEVC format. */
internal object EyeUvcStream {
    fun matches(device: UsbDevice) = device.vendorId == 0x3318 && device.productId == 0x0436 &&
        (0 until device.interfaceCount).map(device::getInterface).any {
            it.interfaceClass == UsbConstants.USB_CLASS_VIDEO && it.interfaceSubclass == 2
        }

    data class Mode(val format: Int, val frame: Int, val width: Int, val height: Int, val interval: Int)

    internal fun findMode(raw: ByteArray, streamId: Int): Mode? {
        val desc = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        fun byte(at: Int) = raw[at].toInt() and 255
        fun word(at: Int) = desc.getShort(at).toInt() and 65535
        var onStream = false
        var format = 0
        var at = 0
        while (at + 2 <= raw.size) {
            val size = byte(at)
            if (size < 2 || at + size > raw.size) break
            if (byte(at + 1) == 4 && size >= 9) {
                onStream = byte(at + 2) == streamId && byte(at + 5) == 14 && byte(at + 6) == 2
                format = 0
            } else if (onStream && byte(at + 1) == 0x24 && size >= 4) {
                when (byte(at + 2)) {
                    0x10 -> format = if (size >= 28 && String(raw, at + 5, 4, Charsets.US_ASCII) == "HEVC") byte(at + 3) else 0
                    0x11 -> if (format != 0 && size >= 26) {
                        val count = byte(at + 21)
                        val intervals = if (count > 0 && size >= 26 + count * 4)
                            (0 until count).map { desc.getInt(at + 26 + it * 4) } else emptyList()
                        val interval = intervals.filter { it > 0 }.minByOrNull { abs(it - 333333) } ?: desc.getInt(at + 17)
                        val mode = Mode(format, byte(at + 3), word(at + 5), word(at + 7), interval)
                        if (mode.frame > 0 && mode.width > 0 && mode.height > 0 && mode.interval > 0) return mode
                    }
                }
            }
            at += size
        }
        return null
    }

    fun read(device: UsbDevice, connection: UsbDeviceConnection, running: () -> Boolean,
             onDiscontinuity: () -> Unit = {},
             onFrame: (Mode, ByteArray) -> Unit) {
        val raw = connection.rawDescriptors
        val (stream, endpoint, mode) = (0 until device.interfaceCount).firstNotNullOfOrNull { index ->
            val candidate = device.getInterface(index)
            if (candidate.interfaceClass != UsbConstants.USB_CLASS_VIDEO || candidate.interfaceSubclass != 2) return@firstNotNullOfOrNull null
            val endpoint = (0 until candidate.endpointCount).map(candidate::getEndpoint).firstOrNull {
                it.direction == UsbConstants.USB_DIR_IN && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
            } ?: return@firstNotNullOfOrNull null
            findMode(raw, candidate.id)?.let { Triple(candidate, endpoint, it) }
        } ?: error("眼镜未公布可用的 HEVC 视频接口")
        // The kernel may bind uvcvideo on insertion. A different app holding the interface should cause a retry.
        if (!connection.claimInterface(stream, false) &&
            !NativeEngine.nativeClaimUvcVideoDriver(connection.fileDescriptor, stream.id)) {
            throw IOException("眼镜视频接口正在被占用")
        }
        try {
            // UVC 1.0 VS_PROBE_CONTROL / VS_COMMIT_CONTROL (26-byte blocks).
            val probe = ByteBuffer.allocate(26).order(ByteOrder.LITTLE_ENDIAN)
            probe.putShort(0, 1)
            probe.put(2, mode.format.toByte())
            probe.put(3, mode.frame.toByte())
            probe.putInt(4, mode.interval)
            fun control(read: Boolean, selector: Int) {
                val n = connection.controlTransfer(if (read) 0xa1 else 0x21, if (read) 0x81 else 1,
                    selector shl 8, stream.id, probe.array(), probe.capacity(), 1000)
                if (n != probe.capacity()) throw IOException("眼镜 UVC 视频协商失败 ($selector, $n)")
            }
            control(false, 1)
            control(true, 1)
            check(probe.get(2).toInt() and 255 == mode.format && probe.get(3).toInt() and 255 == mode.frame) {
                "眼镜未接受 HEVC 视频模式"
            }
            val maxFrame = probe.getInt(18)
            val maxPayload = probe.getInt(22)
            check(maxFrame in 1024..(32 * 1024 * 1024) && maxPayload in 3..(4 * 1024 * 1024)) {
                "眼镜返回了无效的视频缓冲区大小"
            }
            val payload = ByteArray(maxPayload)
            control(false, 2)
            if (stream.alternateSetting != 0 && !connection.setInterface(stream)) {
                throw IOException("无法选择眼镜的视频接口设置")
            }
            Log.i("PointGuideEye", "UVC HEVC ${mode.width}x${mode.height}, interval=${probe.getInt(4)}")

            val assembler = EyePayloadAssembler(maxFrame, onDiscontinuity)
            var lastFrame = SystemClock.elapsedRealtime()
            while (running()) {
                if (SystemClock.elapsedRealtime() - lastFrame >= 7000) throw IOException("眼镜 7 秒内未送出完整视频帧")
                val n = connection.bulkTransfer(endpoint, payload, payload.size, 250)
                if (!running()) break
                val frame = assembler.accept(payload, n) ?: continue
                onFrame(mode, frame)
                lastFrame = SystemClock.elapsedRealtime()
            }
        } finally {
            connection.releaseInterface(stream)
        }
    }
}

/** A truncated access unit must not be concatenated with the next frame or used as a reference. */
internal class EyePayloadAssembler(private val maxFrame: Int, private val onLoss: () -> Unit) {
    private val frame = ByteArrayOutputStream()
    private var fid = -1
    private var discard = false

    fun accept(packet: ByteArray, size: Int): ByteArray? {
        if (size < 2) {
            if (size != 0 && frame.size() > 0) loseFrame()
            return null
        }
        val header = packet[0].toInt() and 255
        val flags = packet[1].toInt() and 255
        val nextFid = flags and 1
        if (nextFid != fid) {
            if (frame.size() > 0) loseFrame()
            discard = false
            fid = nextFid
        }
        if (header !in 2..size || flags and 0x40 != 0 || size - header > maxFrame - frame.size()) {
            loseFrame()
        }
        if (!discard) frame.write(packet, header, size - header)
        if (flags and 2 == 0) return null
        val complete = if (!discard && frame.size() > 0) frame.toByteArray() else null
        frame.reset()
        discard = false
        return complete
    }

    private fun loseFrame() {
        if (!discard) onLoss()
        discard = true
        frame.reset()
    }
}
