package com.pointguide.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EyePayloadAssemblerTest {
    private var losses = 0
    private val assembler = EyePayloadAssembler(4) { losses++ }

    private fun send(flags: Int, vararg bytes: Byte): ByteArray? {
        val packet = byteArrayOf(2, flags.toByte(), *bytes)
        return assembler.accept(packet, packet.size)
    }

    @Test fun assemblesAcrossTransfersAndRemovesVariableHeaders() {
        val first = byteArrayOf(4, 0, 90, 91, 10, 11)
        assertNull(assembler.accept(first, first.size))
        assertArrayEquals(byteArrayOf(10, 11, 12, 13), send(2, 12, 13))
        assertArrayEquals(byteArrayOf(20), send(3, 20))
        assertEquals(0, losses)
    }

    @Test fun missingEndDoesNotSpliceTwoFramesTogether() {
        send(0, 10, 11)
        assertArrayEquals(byteArrayOf(20), send(3, 20))
        assertEquals(1, losses)
    }

    @Test fun transferFailureDiscardsTheRestOfThePartialFrame() {
        send(0, 10)
        assembler.accept(byteArrayOf(), -1)
        assertNull(send(2, 11))
        assertArrayEquals(byteArrayOf(20), send(3, 20))
        assertEquals(1, losses)
    }

    @Test fun rejectsUsbErrorsMalformedHeadersAndOversizeFramesThenResumes() {
        assertNull(send(0x42, 11))
        assertNull(assembler.accept(byteArrayOf(7, 3, 10), 3))
        send(0, 1, 2, 3, 4)
        assertNull(send(2, 5))
        assertArrayEquals(byteArrayOf(20), send(3, 20))
        assertEquals(3, losses)
    }

    @Test fun selectsTheHevcInterfaceAndItsAdvertisedThirtyFpsInterval() {
        fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        // Captured One Pro frame-based format and frame descriptors.
        val stream = bytes("09040B00010E020000")
        val format = bytes("1C241001024845564300001000800000AA00389B7110010000000001")
        val frame = bytes("26241101000008E8050000C40E0000881D0A8B020003000000000A8B020015160500801A0600")
        val raw = stream + format + frame
        assertNull(EyeUvcStream.findMode(raw, 10))
        assertNull(EyeUvcStream.findMode(raw.copyOf(raw.size - 1), 11))
        assertEquals(EyeUvcStream.Mode(1, 1, 2048, 1512, 333333), EyeUvcStream.findMode(raw, 11))
    }
}
