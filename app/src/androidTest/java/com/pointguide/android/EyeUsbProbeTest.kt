package com.pointguide.android

import android.hardware.usb.UsbManager
import android.hardware.usb.UsbConstants
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class EyeUsbProbeTest {
    @Test fun decodeConsecutiveEyeFrames() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val usb = context.getSystemService(UsbManager::class.java)
        val device = usb.deviceList.values.firstOrNull(EyeUvcStream::matches)
        assumeTrue("Connect a One Pro with Eye and grant USB access", device != null && usb.hasPermission(device))
        val eye = checkNotNull(device)
        val conn = checkNotNull(usb.openDevice(eye))
        try {
            val record = InstrumentationRegistry.getArguments().getString("saveClip") == "true"
            val clip = if (record) File(context.cacheDir, "eye-sample.h265").outputStream().buffered() else null
            try {
                val start = SystemClock.elapsedRealtime()
                var count = 0
                var first = 0.0
                var last = 0.0
                EyeHevcDecoder { frame, time ->
                    assertTrue(time > last)
                    assertTrue(frame.width in 1..800 && frame.height in 1..800)
                    assertTrue(frame.data.size == frame.width * frame.height * 4)
                    assertTrue(frame.data[3] == (-1).toByte())
                    if (count++ == 0) first = time
                    last = time
                }.use { decoder ->
                    EyeUvcStream.read(eye, conn, { SystemClock.elapsedRealtime() - start < 10000 }, decoder::resync) { mode, encoded ->
                        decoder.submit(mode, encoded)
                        if (encoded.size > 4 && encoded[0] == 0.toByte() && encoded[1] == 0.toByte() &&
                            (encoded[2] == 1.toByte() || (encoded[2] == 0.toByte() && encoded[3] == 1.toByte()))) {
                            clip?.write(encoded)
                        }
                    }
                }
                Log.i("PointGuideEye", "verified decoded=$count elapsedMs=${last - first}")
                assertTrue("Decoded $count frames over ${last - first} ms", count >= 10 && last - first >= 2000)
            } finally {
                clip?.close()
            }
        } finally {
            conn.close()
        }
    }

    @Test fun restartAndSustainLiveOutput() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val usb = context.getSystemService(UsbManager::class.java)
        val eye = usb.deviceList.values.firstOrNull(EyeUvcStream::matches)
        assumeTrue("Connect and authorize Eye", eye != null && usb.hasPermission(eye))
        val device = checkNotNull(eye)
        val frames = AtomicInteger()
        val lastMs = AtomicLong()
        val error = AtomicReference<String>()
        val source = EyeCameraSource(context, object : FrameSink {
            override fun onFrame(frame: RgbaFrame, timestampMs: Double) {
                lastMs.set(timestampMs.toLong())
                frames.incrementAndGet()
            }
            override fun onError(message: String) { error.set(message) }
            override fun onStatus(message: String) = Unit
        }, {})
        val args = InstrumentationRegistry.getArguments()
        val cycles = args.getString("eyeCycles")?.toInt() ?: 3
        val soakMs = args.getString("eyeSoakMs")?.toLong() ?: 3000L
        try {
            for (cycle in 1..cycles) {
                val start = SystemClock.elapsedRealtime()
                val before = frames.get()
                inst.runOnMainSync {
                    // Cancel even if the preceding session is still negotiating USB.
                    source.start(device)
                    source.stop()
                    source.start(device)
                }
                while (frames.get() < before + 3 && SystemClock.elapsedRealtime() - start < 20000 && error.get() == null) {
                    SystemClock.sleep(50)
                }
                assertTrue(error.get() ?: "No first frames on start $cycle", error.get() == null && frames.get() >= before + 3)
                if (cycle == cycles) {
                    val end = SystemClock.elapsedRealtime() + soakMs
                    while (SystemClock.elapsedRealtime() < end) {
                        SystemClock.sleep(250)
                        assertTrue(error.get() ?: "Eye frame delivery stalled", error.get() == null && SystemClock.elapsedRealtime() - lastMs.get() < 5000)
                    }
                }
                inst.runOnMainSync { source.stop() }
                Log.i("PointGuideEye", "verified cycle=$cycle frames=${frames.get() - before} elapsedMs=${SystemClock.elapsedRealtime() - start}")
            }
        } finally {
            inst.runOnMainSync { source.release() }
        }
    }

    @Test fun retriesBusyInterfaceAndCancelsPendingRetryOnStop() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val usb = context.getSystemService(UsbManager::class.java)
        val eye = usb.deviceList.values.firstOrNull(EyeUvcStream::matches)
        assumeTrue("Connect and authorize Eye", eye != null && usb.hasPermission(eye))
        val device = checkNotNull(eye)
        val stream = (0 until device.interfaceCount).map(device::getInterface).first {
            it.interfaceClass == UsbConstants.USB_CLASS_VIDEO && it.interfaceSubclass == 2 &&
                it.endpointCount > 0
        }
        for (cancel in listOf(true, false)) {
            val interrupted = CountDownLatch(1)
            val frames = CountDownLatch(3)
            val error = AtomicReference<String>()
            val source = EyeCameraSource(context, object : FrameSink {
                override fun onFrame(frame: RgbaFrame, timestampMs: Double) = frames.countDown()
                override fun onError(message: String) { error.set(message) }
                override fun onStatus(message: String) = Unit
            }, { interrupted.countDown() })
            try {
                val owner = checkNotNull(usb.openDevice(device))
                try {
                    assertTrue(owner.claimInterface(stream, false) ||
                        NativeEngine.nativeClaimUvcVideoDriver(owner.fileDescriptor, stream.id))
                    inst.runOnMainSync { source.start(device) }
                    assertTrue("No retry after refused claim", interrupted.await(5, TimeUnit.SECONDS))
                    if (cancel) inst.runOnMainSync { source.stop() }
                } finally {
                    owner.releaseInterface(stream)
                    owner.close()
                }
                if (cancel) {
                    SystemClock.sleep(1800)
                    assertTrue("Stopped session still delivered frames", frames.count == 3L)
                } else {
                    assertTrue("Did not recover after the interface became free: ${error.get()}",
                        frames.await(12, TimeUnit.SECONDS))
                }
                assertTrue(error.get(), error.get() == null)
            } finally {
                inst.runOnMainSync { source.release() }
            }
        }
    }
}
