package com.pointguide.android

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

data class StimPulse(
    val channelId0Based: Int,
    val currentMa: Double,
    val frequencyHz: Int,
    val pulseWidthUs: Int,
    val durationSec: Double,
)

/**
 * Pure Kotlin wireless client for Quanlan RSC-64RS (C64RS, deviceType = 0x39).
 *
 * Implements qlsdk2 0.9.3 binary protocol:
 *  - Listens on TCP 19216 for incoming stimulator connections
 *  - Broadcasts 30-byte SHQuanLan UDP discovery packets to port 54366 every 1s
 *  - Enforces clinical safety limits (current <= 2.5 mA, rate throttling, clean 0x0488 stop)
 */
class QuanlanStimulatorClient(
    private val listener: Listener,
    private val tcpPort: Int = DEFAULT_TCP_PORT,
    private val udpPort: Int = DEFAULT_UDP_PORT,
    @Volatile var targetSerial: String = DEFAULT_DEVICE_SERIAL,
) {
    interface Listener {
        fun onStimulatorStatus(connected: Boolean, summary: String)
        fun onStimulatorError(message: String)
    }

    @Volatile
    var isRunning: Boolean = false
        private set

    @Volatile
    var isConnected: Boolean = false
        private set

    @Volatile
    var deviceName: String = ""
        private set

    @Volatile
    var batteryPercent: Int? = null
        private set

    private val sendLock = Any()
    private val stimActive = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var clientSocket: Socket? = null
    private var scheduler: ScheduledExecutorService? = null
    private var sendExecutor: java.util.concurrent.ExecutorService? = null
    private var acceptThread: Thread? = null
    private var readThread: Thread? = null

    private var deviceType: Int = DEFAULT_DEVICE_TYPE
    private var deviceIdBytes: ByteArray = byteArrayOf(0x39, 0x00, 0x00, 0x01)
    private var lastSentSignature: String = ""
    private var lastSentAtMs: Long = 0L

    fun start() {
        if (isRunning) return
        isRunning = true
        listener.onStimulatorStatus(false, "正在等待全澜刺激器连接 (TCP:$tcpPort)…")

        val exec = Executors.newSingleThreadScheduledExecutor()
        scheduler = exec
        sendExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "QuanlanTcpSend").apply { isDaemon = true }
        }

        acceptThread = Thread({
            runAcceptLoop()
        }, "QuanlanTcpAccept").apply {
            isDaemon = true
            start()
        }

        exec.scheduleAtFixedRate({
            if (isRunning && !isConnected) {
                broadcastDiscoveryPacket()
            } else if (isRunning && isConnected) {
                sendCommand(CMD_QUERY_BATTERY, ByteArray(0))
            }
        }, 0L, 1000L, TimeUnit.MILLISECONDS)
    }

    fun stop() {
        if (!isRunning) return
        stopStimulation()
        isRunning = false
        isConnected = false
        lastSentSignature = ""
        scheduler?.shutdownNow()
        scheduler = null
        sendExecutor?.shutdownNow()
        sendExecutor = null
        runCatching { clientSocket?.close() }
        clientSocket = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        readThread?.interrupt()
        readThread = null
        listener.onStimulatorStatus(false, "刺激器已断开")
    }

    fun updateActivePulses(pulses: List<StimPulse>) {
        if (!isRunning || !isConnected) return
        if (pulses.isEmpty()) {
            if (stimActive.get()) {
                stopStimulation()
            }
            return
        }

        val sanitized = pulses.mapNotNull { p ->
            if (p.channelId0Based !in 0..63) return@mapNotNull null
            val safeMa = p.currentMa.coerceIn(0.0, MAX_SAFE_CURRENT_MA)
            if (safeMa <= 0.0) return@mapNotNull null
            val safeFreq = p.frequencyHz.coerceIn(1, 200)
            val safePw = p.pulseWidthUs.coerceIn(50, 1000)
            val safeDur = p.durationSec.coerceIn(0.05, 5.0)
            StimPulse(p.channelId0Based, safeMa, safeFreq, safePw, safeDur)
        }.distinctBy { it.channelId0Based }

        if (sanitized.isEmpty()) {
            if (stimActive.get()) stopStimulation()
            return
        }

        val sig = sanitized.joinToString("|") {
            "${it.channelId0Based}:${(it.currentMa * 100).roundToInt()}:${it.frequencyHz}:${it.pulseWidthUs}"
        }
        val now = System.currentTimeMillis()
        if (stimActive.get() && sig == lastSentSignature && now - lastSentAtMs < REFRESH_INTERVAL_MS) {
            return
        }
        if (now - lastSentAtMs < MIN_SEND_INTERVAL_MS && sig == lastSentSignature) {
            return
        }

        val body = buildStartStimulationBody(sanitized)
        stimActive.set(true)
        lastSentSignature = sig
        lastSentAtMs = now
        val exec = sendExecutor ?: return
        runCatching {
            exec.execute {
                if (isRunning && isConnected && sendCommand(CMD_START_STIMULATION, body)) {
                    Log.i(TAG, "Sent 0x048C start_stimulation: $sig")
                }
            }
        }
    }

    fun stopStimulation() {
        lastSentSignature = ""
        if (!stimActive.getAndSet(false)) return
        if (isConnected) {
            val exec = sendExecutor
            if (exec != null && !exec.isShutdown) {
                runCatching {
                    exec.execute {
                        if (isConnected) {
                            sendCommand(CMD_STOP_STIMULATION, ByteArray(4))
                            Log.i(TAG, "Sent 0x0488 stop_stimulation")
                        }
                    }
                }
            }
        }
    }

    private fun runAcceptLoop() {
        try {
            val srv = ServerSocket(tcpPort).apply {
                reuseAddress = true
                soTimeout = 1000
            }
            serverSocket = srv
            while (isRunning) {
                try {
                    val sock = srv.accept()
                    handleClientSocket(sock)
                } catch (_: SocketTimeoutException) {
                    continue
                }
            }
        } catch (e: Exception) {
            if (isRunning) {
                Log.w(TAG, "TCP server error", e)
                listener.onStimulatorError("刺激器服务启动失败：${e.message}")
            }
        }
    }

    private fun handleClientSocket(sock: Socket) {
        runCatching { clientSocket?.close() }
        sock.soTimeout = 1000
        sock.tcpNoDelay = true
        clientSocket = sock
        isConnected = true
        deviceName = sock.inetAddress.hostAddress ?: "RSC-64RS"
        listener.onStimulatorStatus(true, "已连接刺激器 ($deviceName)，正在获取设备信息…")

        sendCommand(CMD_GET_DEVICE_INFO, ByteArray(0))

        readThread = Thread({
            readLoop(sock)
        }, "QuanlanTcpRead").apply {
            isDaemon = true
            start()
        }
    }

    private fun readLoop(sock: Socket) {
        val buf = ByteArrayOutputStream()
        val tmp = ByteArray(2048)
        try {
            val input: InputStream = sock.getInputStream()
            while (isRunning && !sock.isClosed) {
                val n = try {
                    input.read(tmp)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                if (n <= 0) break
                buf.write(tmp, 0, n)
                val remaining = processIncomingBuffer(buf.toByteArray())
                buf.reset()
                if (remaining.isNotEmpty()) {
                    buf.write(remaining)
                }
            }
        } catch (e: Exception) {
            if (isRunning) {
                Log.w(TAG, "TCP read loop ended", e)
            }
        } finally {
            if (clientSocket === sock) {
                isConnected = false
                stimActive.set(false)
                clientSocket = null
                if (isRunning) {
                    listener.onStimulatorStatus(false, "刺激器连接已断开，等待重连…")
                }
            }
            runCatching { sock.close() }
        }
    }

    private fun processIncomingBuffer(data: ByteArray): ByteArray {
        var offset = 0
        while (offset + HEADER_LEN + 2 <= data.size) {
            if (data[offset] != 0x5A.toByte() || data[offset + 1] != 0xA5.toByte()) {
                offset++
                continue
            }
            val pktLen = ByteBuffer.wrap(data, offset + 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (pktLen < HEADER_LEN + 2 || pktLen > 65536) {
                offset++
                continue
            }
            if (offset + pktLen > data.size) {
                break
            }
            val frame = data.copyOfRange(offset, offset + pktLen)
            offset += pktLen

            val expectedCrc = ((frame[pktLen - 1].toInt() and 0xFF) shl 8) or (frame[pktLen - 2].toInt() and 0xFF)
            val actualCrc = crc16(frame, 0, pktLen - 2)
            if (expectedCrc != actualCrc) {
                Log.w(TAG, "CRC mismatch on incoming frame")
                continue
            }
            val cmdCode = ((frame[13].toInt() and 0xFF) shl 8) or (frame[12].toInt() and 0xFF)
            val body = frame.copyOfRange(HEADER_LEN, pktLen - 2)
            handleFrame(cmdCode, body)
        }
        return if (offset < data.size) data.copyOfRange(offset, data.size) else ByteArray(0)
    }

    private fun handleFrame(cmdCode: Int, body: ByteArray) {
        Log.i(TAG, "Recv frame cmd=0x${cmdCode.toString(16)} bodyLen=${body.size}")
        when (cmdCode) {
            CMD_GET_DEVICE_INFO -> {
                if (body.size >= 41) {
                    deviceIdBytes = body.copyOfRange(9, 13)
                    deviceType = ByteBuffer.wrap(body, 13, 4).order(ByteOrder.LITTLE_ENDIAN).int and 0xFF
                    val nameRaw = body.copyOfRange(25, 41)
                    val nulIdx = nameRaw.indexOf(0.toByte()).let { if (it >= 0) it else nameRaw.size }
                    deviceName = String(nameRaw, 0, nulIdx, Charsets.UTF_8).ifBlank { "RSC-64RS" }
                    Log.i(TAG, "Connected device: name=$deviceName type=0x${deviceType.toString(16)}")
                    listener.onStimulatorStatus(true, "已连接：$deviceName")
                }
            }
            CMD_QUERY_BATTERY -> {
                if (body.size >= 13 && body[8].toInt() == 0) {
                    batteryPercent = body[11].toInt() and 0xFF
                    listener.onStimulatorStatus(true, "已连接：$deviceName (${batteryPercent}%)")
                }
            }
            CMD_STOP_NOTIFY -> {
                stimActive.set(false)
                Log.i(TAG, "Stimulation stopped notification (0x048D)")
            }
            CMD_STIM_ALARM -> {
                val ch = if (body.size >= 10) (body[9].toInt() and 0xFF) else -1
                Log.i(TAG, "Hardware stim alarm (0x048E) ch=$ch")
                val bat = batteryPercent?.let { " ($it%)" } ?: ""
                listener.onStimulatorStatus(true, "已连接：$deviceName$bat | 真机响应刺激(0x48E)")
            }
        }
    }

    private fun sendCommand(cmdCode: Int, body: ByteArray): Boolean {
        val sock = clientSocket ?: return false
        val frame = packFrame(cmdCode, body, deviceType, deviceIdBytes)
        return synchronized(sendLock) {
            try {
                sock.getOutputStream().write(frame)
                sock.getOutputStream().flush()
                true
            } catch (e: Exception) {
                Log.w(TAG, "Send cmd 0x${cmdCode.toString(16)} failed", e)
                false
            }
        }
    }

    private fun broadcastDiscoveryPacket() {
        val localIps = findLocalIpv4Addresses()
        if (localIps.isEmpty()) return
        runCatching {
            DatagramSocket().use { udp ->
                udp.broadcast = true
                for (ip in localIps) {
                    val ipBytes = ip.address
                    val pkt = buildDiscoveryPacket(ipBytes, tcpPort, targetSerial)
                    val subnetBcast = "${ipBytes[0].toInt() and 0xFF}.${ipBytes[1].toInt() and 0xFF}.${ipBytes[2].toInt() and 0xFF}.255"
                    for (host in listOf(subnetBcast, "255.255.255.255")) {
                        runCatching {
                            val addr = InetAddress.getByName(host)
                            udp.send(DatagramPacket(pkt, pkt.size, addr, udpPort))
                        }
                    }
                }
            }
        }
    }

    companion object {
        private const val TAG = "QuanlanStim"
        const val DEFAULT_TCP_PORT = 19216
        const val DEFAULT_UDP_PORT = 54366
        const val DEFAULT_DEVICE_TYPE = 0x39
        const val DEFAULT_DEVICE_SERIAL = "390025310061"
        const val MAX_SAFE_CURRENT_MA = 2.5
        private const val MIN_SEND_INTERVAL_MS = 120L
        private const val REFRESH_INTERVAL_MS = 450L
        private const val HEADER_LEN = 14

        private const val CMD_HANDSHAKE = 0x0001
        private const val CMD_QUERY_BATTERY = 0x0016
        private const val CMD_GET_DEVICE_INFO = 0x0017
        private const val CMD_STOP_STIMULATION = 0x0488
        private const val CMD_START_STIMULATION = 0x048C
        private const val CMD_STOP_NOTIFY = 0x048D
        private const val CMD_STIM_ALARM = 0x048E

        private val CRC_HI = intArrayOf(
            0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0, 0x80, 0x41, 0x01, 0xC0,
            0x80, 0x41, 0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0, 0x80, 0x41,
            0x00, 0xC1, 0x81, 0x40, 0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0,
            0x80, 0x41, 0x01, 0xC0, 0x80, 0x41, 0x00, 0xC1, 0x81, 0x40,
            0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0, 0x80, 0x41, 0x00, 0xC1,
            0x81, 0x40, 0x01, 0xC0, 0x80, 0x41, 0x01, 0xC0, 0x80, 0x41,
            0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0, 0x80, 0x41, 0x00, 0xC1,
            0x81, 0x40, 0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0, 0x80, 0x41,
            0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0, 0x80, 0x41, 0x01, 0xC0,
            0x80, 0x41, 0x00, 0xC1, 0x81, 0x40, 0x00, 0xC1, 0x81, 0x40,
            0x01, 0xC0, 0x80, 0x41, 0x01, 0xC0, 0x80, 0x41, 0x00, 0xC1,
            0x81, 0x40, 0x01, 0xC0, 0x80, 0x41, 0x00, 0xC1, 0x81, 0x40,
            0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0, 0x80, 0x41, 0x01, 0xC0,
            0x80, 0x41, 0x00, 0xC1, 0x81, 0x40, 0x00, 0xC1, 0x81, 0x40,
            0x01, 0xC0, 0x80, 0x41, 0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0,
            0x80, 0x41, 0x01, 0xC0, 0x80, 0x41, 0x00, 0xC1, 0x81, 0x40,
            0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0, 0x80, 0x41, 0x01, 0xC0,
            0x80, 0x41, 0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0, 0x80, 0x41,
            0x00, 0xC1, 0x81, 0x40, 0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0,
            0x80, 0x41, 0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0, 0x80, 0x41,
            0x01, 0xC0, 0x80, 0x41, 0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0,
            0x80, 0x41, 0x00, 0xC1, 0x81, 0x40, 0x00, 0xC1, 0x81, 0x40,
            0x01, 0xC0, 0x80, 0x41, 0x01, 0xC0, 0x80, 0x41, 0x00, 0xC1,
            0x81, 0x40, 0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0, 0x80, 0x41,
            0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0, 0x80, 0x41, 0x01, 0xC0,
            0x80, 0x41, 0x00, 0xC1, 0x81, 0x40,
        )

        private val CRC_LO = intArrayOf(
            0x00, 0xC0, 0xC1, 0x01, 0xC3, 0x03, 0x02, 0xC2, 0xC6, 0x06,
            0x07, 0xC7, 0x05, 0xC5, 0xC4, 0x04, 0xCC, 0x0C, 0x0D, 0xCD,
            0x0F, 0xCF, 0xCE, 0x0E, 0x0A, 0xCA, 0xCB, 0x0B, 0xC9, 0x09,
            0x08, 0xC8, 0xD8, 0x18, 0x19, 0xD9, 0x1B, 0xDB, 0xDA, 0x1A,
            0x1E, 0xDE, 0xDF, 0x1F, 0xDD, 0x1D, 0x1C, 0xDC, 0x14, 0xD4,
            0xD5, 0x15, 0xD7, 0x17, 0x16, 0xD6, 0xD2, 0x12, 0x13, 0xD3,
            0x11, 0xD1, 0xD0, 0x10, 0xF0, 0x30, 0x31, 0xF1, 0x33, 0xF3,
            0xF2, 0x32, 0x36, 0xF6, 0xF7, 0x37, 0xF5, 0x35, 0x34, 0xF4,
            0x3C, 0xFC, 0xFD, 0x3D, 0xFF, 0x3F, 0x3E, 0xFE, 0xFA, 0x3A,
            0x3B, 0xFB, 0x39, 0xF9, 0xF8, 0x38, 0x28, 0xE8, 0xE9, 0x29,
            0xEB, 0x2B, 0x2A, 0xEA, 0xEE, 0x2E, 0x2F, 0xEF, 0x2D, 0xED,
            0xEC, 0x2C, 0xE4, 0x24, 0x25, 0xE5, 0x27, 0xE7, 0xE6, 0x26,
            0x22, 0xE2, 0xE3, 0x23, 0xE1, 0x21, 0x20, 0xE0, 0xA0, 0x60,
            0x61, 0xA1, 0x63, 0xA3, 0xA2, 0x62, 0x66, 0xA6, 0xA7, 0x67,
            0xA5, 0x65, 0x64, 0xA4, 0x6C, 0xAC, 0xAD, 0x6D, 0xAF, 0x6F,
            0x6E, 0xAE, 0xAA, 0x6A, 0x6B, 0xAB, 0x69, 0xA9, 0xA8, 0x68,
            0x78, 0xB8, 0xB9, 0x79, 0xBB, 0x7B, 0x7A, 0xBA, 0xBE, 0x7E,
            0x7F, 0xBF, 0x7D, 0xBD, 0xBC, 0x7C, 0xB4, 0x74, 0x75, 0xB5,
            0x77, 0xB7, 0xB6, 0x76, 0x72, 0xB2, 0xB3, 0x73, 0xB1, 0x71,
            0x70, 0xB0, 0x50, 0x90, 0x91, 0x51, 0x93, 0x53, 0x52, 0x92,
            0x96, 0x56, 0x57, 0x97, 0x55, 0x95, 0x94, 0x54, 0x9C, 0x5C,
            0x5D, 0x9D, 0x5F, 0x9F, 0x9E, 0x5E, 0x5A, 0x9A, 0x9B, 0x5B,
            0x99, 0x59, 0x58, 0x98, 0x88, 0x48, 0x49, 0x89, 0x4B, 0x8B,
            0x8A, 0x4A, 0x4E, 0x8E, 0x8F, 0x4F, 0x8D, 0x4D, 0x4C, 0x8C,
            0x44, 0x84, 0x85, 0x45, 0x87, 0x47, 0x46, 0x86, 0x82, 0x42,
            0x43, 0x83, 0x41, 0x81, 0x80, 0x40,
        )

        fun crc16(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
            var hi = 0xFF
            var lo = 0xFF
            for (i in offset until offset + length) {
                val idx = hi xor (data[i].toInt() and 0xFF)
                hi = lo xor CRC_HI[idx]
                lo = CRC_LO[idx]
            }
            return (hi shl 8) or lo
        }

        fun encodeSerialMask(serial: String): ByteArray {
            val clean = serial.trim()
            val hex = if (clean.length == 12 && clean.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) {
                "F0${clean.substring(0, 2)}FFFFFFFF${clean.substring(4)}"
            } else {
                "F039FFFFFFFF25310061"
            }
            return ByteArray(10) { i ->
                hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }

        fun buildDiscoveryPacket(
            ipBytes: ByteArray,
            tcpPort: Int,
            serial: String = DEFAULT_DEVICE_SERIAL,
        ): ByteArray {
            val out = ByteArray(30)
            val prefix = "SHQuanLan\u0000".toByteArray(Charsets.US_ASCII)
            System.arraycopy(prefix, 0, out, 0, 10)
            out[10] = 0x10
            out[11] = 0x00
            val mask = encodeSerialMask(serial)
            System.arraycopy(mask, 0, out, 12, 10)
            System.arraycopy(ipBytes, 0, out, 22, 4)
            out[26] = ((tcpPort ushr 8) and 0xFF).toByte()
            out[27] = (tcpPort and 0xFF).toByte()
            val crc = crc16(out, 0, 28)
            out[28] = (crc and 0xFF).toByte()
            out[29] = ((crc ushr 8) and 0xFF).toByte()
            return out
        }

        fun packFrame(cmdCode: Int, body: ByteArray, deviceType: Int, deviceId: ByteArray): ByteArray {
            val pktLen = HEADER_LEN + body.size + 2
            val bb = ByteBuffer.allocate(pktLen).order(ByteOrder.LITTLE_ENDIAN)
            bb.put(0x5A.toByte())
            bb.put(0xA5.toByte())
            bb.put(0x02.toByte())
            bb.put((deviceType and 0xFF).toByte())
            for (i in 3 downTo 0) {
                bb.put(deviceId.getOrElse(i) { 0 })
            }
            bb.putInt(pktLen)
            bb.putShort(cmdCode.toShort())
            bb.put(body)
            val raw = bb.array()
            val crc = crc16(raw, 0, pktLen - 2)
            raw[pktLen - 2] = (crc and 0xFF).toByte()
            raw[pktLen - 1] = ((crc ushr 8) and 0xFF).toByte()
            return raw
        }

        fun buildStartStimulationBody(pulses: List<StimPulse>): ByteArray {
            val maxDurationMs = pulses.maxOf { (it.durationSec * 1000.0).roundToInt() }.coerceAtLeast(50)
            val bitmap = ByteArray(8)
            for (p in pulses) {
                val byteIdx = p.channelId0Based / 8
                val bitIdx = p.channelId0Based % 8
                bitmap[byteIdx] = (bitmap[byteIdx].toInt() or (1 shl bitIdx)).toByte()
            }

            val bb = ByteBuffer.allocate(25 + pulses.size * 46).order(ByteOrder.LITTLE_ENDIAN)
            bb.put(bitmap)
            bb.putInt(maxDurationMs)
            bb.putInt(25000) // interval_time
            bb.putInt(1)     // characteristic
            bb.put(0.toByte()) // mode
            bb.putInt(0)     // repeats

            for (p in pulses) {
                val durMs = (p.durationSec * 1000.0).roundToInt().coerceAtLeast(50)
                bb.put((p.channelId0Based and 0xFF).toByte())
                bb.put(1.toByte()) // WaveForm.PULSE
                bb.putInt((p.currentMa * 1_000_000.0).roundToInt())
                bb.putShort(p.frequencyHz.toShort())
                bb.putShort(p.pulseWidthUs.toShort())
                bb.putFloat(1.0f) // pulse_width_ratio
                bb.putShort(0)    // pulse_interval
                bb.putShort(1)    // with_group_repeats
                bb.putInt(0)      // pulse_time_f
                bb.putInt(0)      // pulse_time_out
                bb.putInt(0)      // pulse_time_idle
                bb.putInt(0)      // delay_time ms
                bb.putInt(0)      // ramp_up ms
                bb.putInt(durMs)  // total duration ms
                bb.putInt(0)      // ramp_down ms
            }
            return bb.array()
        }

        private fun findLocalIpv4Addresses(): List<Inet4Address> {
            val preferred = mutableListOf<Inet4Address>()
            val others = mutableListOf<Inet4Address>()
            runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
                while (ifaces.hasMoreElements()) {
                    val iface = ifaces.nextElement()
                    if (!iface.isUp || iface.isLoopback) continue
                    val isWifi = iface.name.startsWith("wlan", ignoreCase = true)
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            if (isWifi) preferred.add(addr) else others.add(addr)
                        }
                    }
                }
            }
            return preferred + others
        }
    }
}
