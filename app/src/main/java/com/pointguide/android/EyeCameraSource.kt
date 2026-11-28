package com.pointguide.android

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.MediaCodec
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.IOException
import java.util.concurrent.Executors

internal class EyeCameraSource(private val context: Context, private val sink: FrameSink,
                              private val onInterrupted: () -> Unit) {
    private val usb = context.getSystemService(UsbManager::class.java)
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var generation = 0
    private var permissionReceiver: BroadcastReceiver? = null
    var deviceName: String? = null
        private set

    fun start(device: UsbDevice) {
        stop()
        deviceName = device.deviceName
        val session = generation
        if (usb.hasPermission(device)) {
            capture(device, session)
            return
        }
        val action = "${context.packageName}.EYE_USB_PERMISSION.$session"
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (generation != session || intent.action != action) return
                clearReceiver()
                if (usb.hasPermission(device)) capture(device, session)
                else sink.onError("未获得 XREAL Eye 的 USB 权限")
            }
        }
        permissionReceiver = receiver
        ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        val result = PendingIntent.getBroadcast(context, session, Intent(action).setPackage(context.packageName),
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE)
        try {
            usb.requestPermission(device, result)
        } catch (e: RuntimeException) {
            clearReceiver()
            sink.onError("无法申请 XREAL Eye USB 权限：${e.message}")
        }
    }

    private fun capture(device: UsbDevice, session: Int, attempt: Int = 0) {
        if (attempt == 0) sink.onStatus("正在等待 XREAL Eye 视频…")
        worker.execute {
            if (generation != session) return@execute
            try {
                val connection = usb.openDevice(device) ?: throw IOException("无法打开眼镜 USB 设备")
                try {
                    var count = 0
                    EyeHevcDecoder { frame, time ->
                        if (generation == session) {
                            if (++count == 1 || count % 150 == 0) {
                                Log.i("PointGuideEye", "decoded=$count rgba=${frame.width}x${frame.height} t=$time")
                            }
                            sink.onFrame(frame, time)
                        }
                    }.use { decoder ->
                        EyeUvcStream.read(device, connection, { generation == session }, decoder::resync, decoder::submit)
                    }
                } finally {
                    connection.close()
                }
            } catch (e: Exception) {
                if (generation == session) {
                    Log.w("PointGuideEye", "Eye capture failed", e)
                    main.post {
                        if (generation != session) return@post
                        val recoverable = e is IOException || e is MediaCodec.CodecException && (e.isRecoverable || e.isTransient)
                        if (recoverable && attempt < 2 && usb.deviceList.containsKey(device.deviceName) && usb.hasPermission(device)) {
                            onInterrupted()
                            sink.onStatus("眼镜视频中断，正在重连（${attempt + 1}/2）…")
                            main.postDelayed({
                                if (generation == session) capture(device, session, attempt + 1)
                            }, 500L * (attempt + 1))
                        } else {
                            sink.onError("XREAL Eye：${e.message}")
                        }
                    }
                }
            }
        }
    }

    private fun clearReceiver() {
        permissionReceiver?.let(context::unregisterReceiver)
        permissionReceiver = null
    }

    fun stop() {
        generation++
        deviceName = null
        clearReceiver()
    }

    fun release() {
        stop()
        worker.shutdown()
    }
}
