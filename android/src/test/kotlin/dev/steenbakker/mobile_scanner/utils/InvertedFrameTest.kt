package dev.steenbakker.mobile_scanner.utils

import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertContentEquals

internal class InvertedFrameTest {
    @Test
    fun copyInvertedLuma_packedPlane_isInverted() {
        val plane: ByteArray = byteArrayOf(0, 1, 127, 128.toByte(), 254.toByte(), 255.toByte())
        val destination: ByteArray = ByteArray(6)

        InvertedFrameBuilder.copyInvertedLuma(ByteBuffer.wrap(plane), 3, 3, 2, destination)

        assertContentEquals(byteArrayOf(255.toByte(), 254.toByte(), 128.toByte(), 127, 1, 0), destination)
    }

    @Test
    fun copyInvertedLuma_paddedRows_dropsThePadding() {
        // Width 2, row stride 4 (2 bytes of padding per row), and a last row without padding, as camera planes come.
        val plane: ByteArray = byteArrayOf(10, 20, 99, 99, 30, 40, 99, 99, 50, 60)
        val destination: ByteArray = ByteArray(6)

        InvertedFrameBuilder.copyInvertedLuma(ByteBuffer.wrap(plane), 4, 2, 3, destination)

        assertContentEquals(byteArrayOf(245.toByte(), 235.toByte(), 225.toByte(), 215.toByte(), 205.toByte(), 195.toByte()), destination)
    }

    @Test
    fun copyInvertedLuma_leavesTheChromaAlone() {
        val plane: ByteArray = byteArrayOf(0, 0, 0, 0)
        val destination: ByteArray = byteArrayOf(9, 9, 9, 9, 0x80.toByte(), 0x80.toByte())

        InvertedFrameBuilder.copyInvertedLuma(ByteBuffer.wrap(plane), 2, 2, 2, destination)

        assertContentEquals(byteArrayOf(255.toByte(), 255.toByte(), 255.toByte(), 255.toByte(), 0x80.toByte(), 0x80.toByte()), destination)
    }
}
