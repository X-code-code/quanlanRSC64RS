package com.pointguide.android

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.PixelFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import com.serenegiant.opengl.renderer.RendererHolder
import com.serenegiant.usb.Size
import com.serenegiant.usb.USBMonitor
import com.serenegiant.usb.UVCCamera
import com.serenegiant.usb.UVCControl
import com.serenegiant.usb.UVCParam
import java.nio.ByteBuffer
import kotlin.math.abs

interface FrameSink {
    fun onFrame(frame: RgbaFrame, timestampMs: Double)
    fun onStatus(message: String)
    fun onError(message: String)
}

class UvcCameraSource(
    private val context: Context,
    private val sink: FrameSink,
) {
    private var thread: HandlerThread? = null
    private var worker: Handler? = null
    private var monitor: USBMonitor? = null
    private var camera: UVCCamera? = null
    private var renderer: RendererHolder? = null
    private var imageReader: ImageReader? = null
    private var previousExposurePriority: Int? = null
    private var targetDevice: UsbDevice? = null
    private var packedBuffer: ByteArray? = null

    fun findVideoDevices(): List<UsbDevice> {
        val usb = context.getSystemService(UsbManager::class.java)
        return usb.deviceList.values.filter { d ->
            d.deviceClass == UsbConstants.USB_CLASS_VIDEO ||
                (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_VIDEO }
        }.sortedBy { it.deviceName }
    }

    fun start(device: UsbDevice? = null) {
        stop()
        val devices = findVideoDevices()
        val chosen = device ?: devices.firstOrNull()
        if (chosen == null) {
            sink.onError("未检测到 USB-C UVC 摄像头，请确认 OTG 连接")
            return
        }
        targetDevice = chosen
        val t = HandlerThread("UvcCapture").also { it.start(); thread = it }
        val w = Handler(t.looper).also { worker = it }
        sink.onStatus("正在请求 USB 摄像头权限 (${chosen.productName ?: chosen.deviceName})…")

        monitor = USBMonitor(context, object : USBMonitor.OnDeviceConnectListener {
            override fun onAttach(d: UsbDevice) = Unit

            override fun onDetach(d: UsbDevice) {
                if (d.deviceId == targetDevice?.deviceId) {
                    sink.onError("USB-C 摄像头已断开")
                    stop()
                }
            }

            override fun onDeviceOpen(d: UsbDevice, ctrl: USBMonitor.UsbControlBlock, createNew: Boolean) {
                if (d.deviceId == targetDevice?.deviceId && camera == null) {
                    openUvc(ctrl)
                }
            }

            override fun onDeviceClose(d: UsbDevice, ctrl: USBMonitor.UsbControlBlock) {
                if (d.deviceId == targetDevice?.deviceId) {
                    sink.onStatus("USB-C 摄像头连接已关闭")
                }
            }

            override fun onCancel(d: UsbDevice) {
                sink.onError("未授予 USB 设备权限")
            }

            override fun onError(d: UsbDevice, error: USBMonitor.USBException) {
                sink.onError("USB 摄像头异常：${error.message}")
            }
        }, w).also {
            it.register()
            it.requestPermission(chosen)
        }
    }

    private fun openUvc(ctrl: USBMonitor.UsbControlBlock) {
        val w = worker ?: return
        try {
            val uvc = UVCCamera(UVCParam()).also { camera = it }
            val openRc = uvc.open(ctrl)
            Log.i("UvcCameraSource", "uvc.open(ctrl) rc=$openRc device=${ctrl.device.productName} vid=${ctrl.device.vendorId} pid=${ctrl.device.productId}")
            if (openRc != 0) {
                sink.onError("无法打开 USB-C 摄像头 (rc=$openRc)")
                return
            }
            val rawSizes = uvc.supportedSizeList.orEmpty()
            Log.i("UvcCameraSource", "supportedSizeList count=${rawSizes.size}: ${rawSizes.joinToString { "${it.width}x${it.height}@${it.fps}(t=${it.type})" }}")
            val chosenSize = rawSizes.filter { it.width <= 1280 && it.height <= 720 && it.fps in 15..35 }
                .minByOrNull { abs(it.width * it.height - 640 * 480) }
                ?: rawSizes.filter { it.width <= 1280 && it.height <= 720 }
                    .minByOrNull { abs(it.width * it.height - 640 * 480) }
                ?: rawSizes.minByOrNull { abs(it.width * it.height - 640 * 480) }
            if (chosenSize == null) {
                sink.onError("USB-C 摄像头没有可用分辨率模式")
                return
            }
            val mode = CameraMode(chosenSize.type, chosenSize.width, chosenSize.height, chosenSize.fps)
            Log.i("UvcCameraSource", "Chosen exact UVC Size: ${chosenSize.width}x${chosenSize.height}@${chosenSize.fps} type=${chosenSize.type}")
            uvc.setPreviewSize(chosenSize)
            previousExposurePriority = requestConstantFrameRate(uvc.control)

            val needed = mode.width * mode.height * 4
            var cbFrames = 0
            val gotFirstFrame = java.util.concurrent.atomic.AtomicBoolean(false)
            uvc.setFrameCallback({ frame ->
                gotFirstFrame.set(true)
                val cap = frame.remaining()
                if (cbFrames < 3) {
                    cbFrames++
                    Log.i("UvcCameraSource", "FrameCallback #$cbFrames: bytes=$cap expected=$needed (${mode.width}x${mode.height})")
                }
                if (cap >= needed) {
                    val dst = packedBuffer?.takeIf { it.size == needed } ?: ByteArray(needed).also { packedBuffer = it }
                    frame.get(dst, 0, needed)
                    sink.onFrame(RgbaFrame(dst.copyOf(), mode.width, mode.height), SystemClock.elapsedRealtime().toDouble())
                }
            }, UVCCamera.PIXEL_FORMAT_RGBX)

            val render = RendererHolder(mode.width, mode.height, null).also { renderer = it }
            uvc.setPreviewDisplay(render.primarySurface)
            uvc.startPreview()
            sink.onStatus("USB-C 摄像头已运行：${mode.width}×${mode.height} @ ${mode.fps}fps")
            w.postDelayed({
                if (camera === uvc && !gotFirstFrame.get()) {
                    sink.onError("眼镜 UVC 未输出画面帧（该设备为 XREAL 专有 uvc_bulk，请唤醒外置相机 102 或切到“手机后置”）")
                }
            }, 3000L)
        } catch (e: Exception) {
            sink.onError("USB-C 启动失败：${e.message}")
            stop()
        }
    }

    fun stop() {
        val w = worker
        val cleanup = {
            runCatching { camera?.stopPreview() }
            runCatching { renderer?.removeSlaveSurface(1) }
            previousExposurePriority?.let { p ->
                runCatching { camera?.control?.setAutoExposurePriority(p) }
            }
            previousExposurePriority = null
            runCatching { camera?.destroy(true) }
            camera = null
            runCatching { imageReader?.close() }
            imageReader = null
            runCatching { renderer?.release() }
            renderer = null
            runCatching { monitor?.destroy() }
            monitor = null
        }
        if (w != null && thread?.isAlive == true && Thread.currentThread() !== thread) {
            w.post(cleanup)
            thread?.quitSafely()
        } else {
            cleanup()
            thread?.quitSafely()
        }
        thread = null
        worker = null
        targetDevice = null
    }

    private fun requestConstantFrameRate(control: UVCControl): Int? {
        if (!runCatching { control.isAutoExposurePriorityEnable }.getOrDefault(false)) return null
        val prev = runCatching { control.autoExposurePriority }.getOrNull() ?: return null
        runCatching { control.setAutoExposurePriority(0) }
        return prev
    }
}

class PhoneCameraSource(
    private val context: Context,
    private val sink: FrameSink,
) {
    private var thread: HandlerThread? = null
    private var worker: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var rgbaBuffer: ByteArray? = null

    @SuppressLint("MissingPermission")
    fun start(displayRotationDeg: Int = 0, preferExternal: Boolean = false) {
        stop()
        val mgr = context.getSystemService(CameraManager::class.java)
        val extId = findExternalCameraId(mgr)
        val chosenId = if (preferExternal) {
            extId
        } else {
            mgr.cameraIdList.firstOrNull { id ->
                id != extId && mgr.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            } ?: mgr.cameraIdList.firstOrNull()
        }
        if (chosenId == null) {
            sink.onError(if (preferExternal) "眼镜外置摄像头已断开" else "未找到可用的 Camera2 摄像头")
            return
        }
        val isExternal = chosenId == extId
        val chars = mgr.getCameraCharacteristics(chosenId)
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: if (isExternal) 0 else 90
        val relativeRotation = if (isExternal) {
            sensorOrientation % 360
        } else {
            (sensorOrientation - displayRotationDeg + 360) % 360
        }
        val sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.YUV_420_888)
            ?.toList().orEmpty()
        val targetSize = sizes.filter { it.width in 320..960 && it.height in 240..720 }
            .minByOrNull { abs(it.width * it.height - 640 * 480) }
            ?: sizes.minByOrNull { abs(it.width * it.height - 640 * 480) }
        if (targetSize == null) {
            sink.onError("手机摄像头没有可用分辨率")
            return
        }

        val t = HandlerThread("PhoneCamera").also { it.start(); thread = it }
        val w = Handler(t.looper).also { worker = it }
        val reader = ImageReader.newInstance(targetSize.width, targetSize.height, ImageFormat.YUV_420_888, 2).also {
            imageReader = it
        }
        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val width = img.width
                val height = img.height
                val outSize = width * height * 4
                val out = rgbaBuffer?.takeIf { it.size == outSize } ?: ByteArray(outSize).also { rgbaBuffer = it }
                val planes = img.planes
                NativeEngine.nativeYuv420ToRgba(
                    planes[0].buffer, planes[0].rowStride,
                    planes[1].buffer, planes[2].buffer,
                    planes[1].rowStride, planes[1].pixelStride,
                    width, height, relativeRotation, out,
                )
                val outW = if (relativeRotation == 90 || relativeRotation == 270) height else width
                val outH = if (relativeRotation == 90 || relativeRotation == 270) width else height
                sink.onFrame(RgbaFrame(out.copyOf(), outW, outH), SystemClock.elapsedRealtime().toDouble())
            } catch (e: Exception) {
                Log.w("PhoneCameraSource", "Frame read error", e)
            } finally {
                img.close()
            }
        }, w)

        try {
            mgr.openCamera(chosenId, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    cameraDevice = cam
                    @Suppress("DEPRECATION")
                    cam.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            session = s
                            val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(reader.surface)
                            }.build()
                            s.setRepeatingRequest(req, null, w)
                            val label = if (isExternal) "眼镜外置摄像头 ($chosenId)" else "手机后置摄像头 ($chosenId)"
                            sink.onStatus("${label}已运行：${targetSize.width}×${targetSize.height}")
                        }

                        override fun onConfigureFailed(s: CameraCaptureSession) {
                            sink.onError("手机摄像头会话创建失败")
                        }
                    }, w)
                }

                override fun onDisconnected(cam: CameraDevice) {
                    cam.close()
                    cameraDevice = null
                }

                override fun onError(cam: CameraDevice, error: Int) {
                    cam.close()
                    cameraDevice = null
                    sink.onError("手机摄像头打开失败 ($error)")
                }
            }, w)
        } catch (e: Exception) {
            sink.onError("无法启动手机摄像头：${e.message}")
            stop()
        }
    }

    fun stop() {
        runCatching { session?.close() }
        session = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
        thread?.quitSafely()
        thread = null
        worker = null
    }

    companion object {
        fun findExternalCameraId(mgr: CameraManager): String? {
            return mgr.cameraIdList.firstOrNull { id ->
                val chars = runCatching { mgr.getCameraCharacteristics(id) }.getOrNull() ?: return@firstOrNull false
                val hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                hwLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL ||
                    facing == CameraCharacteristics.LENS_FACING_EXTERNAL ||
                    (id.toIntOrNull() ?: 0) >= 100
            }
        }
    }
}
