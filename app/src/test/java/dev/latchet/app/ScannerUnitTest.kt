package dev.latchet.app

import android.hardware.camera2.CameraMetadata
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class ScannerUnitTest {
    @Test fun extractLuminanceCopiesTightlyPackedPlane() {
        val data = byteArrayOf(1, 2, 3, 4, 5, 6)
        val out = extractLuminance(ByteBuffer.wrap(data), width = 3, height = 2, rowStride = 3, pixelStride = 1)
        assertArrayEquals(data, out)
    }

    @Test fun extractLuminanceStripsRowPaddingIncludingUnpaddedLastRow() {
        // 3x2 image with rowStride=5 and no trailing padding after the last row (capacity = 5 + 3 = 8).
        val data = byteArrayOf(
            10, 11, 12, 99, 99,
            20, 21, 22,
        )
        val out = extractLuminance(ByteBuffer.wrap(data), width = 3, height = 2, rowStride = 5, pixelStride = 1)
        assertArrayEquals(byteArrayOf(10, 11, 12, 20, 21, 22), out)
    }

    @Test fun extractLuminanceHandlesPixelStrideGreaterThanOne() {
        val data = byteArrayOf(
            1, 0, 2, 0, 3, 0,
            4, 0, 5, 0, 6, 0,
        )
        val out = extractLuminance(ByteBuffer.wrap(data), width = 3, height = 2, rowStride = 6, pixelStride = 2)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6), out)
    }

    @Test fun decodeQrReadsPayloadFromPaddedLuminanceFrame() {
        val payload = "latchet1_aebagbafaydqqcikbmga2dqpca.lropxugvofkmpwcqqufmu5pmde.join.example.com"
        val size = 256
        val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, size, size)
        val rowStride = size + 16
        val raw = ByteArray((size - 1) * rowStride + size)
        for (y in 0 until size) {
            val rowOffset = y * rowStride
            for (x in 0 until size) {
                raw[rowOffset + x] = if (matrix.get(x, y)) 0 else 255.toByte()
            }
        }
        val luminance = extractLuminance(ByteBuffer.wrap(raw), size, size, rowStride, pixelStride = 1)
        assertEquals(payload, decodeQr(QRCodeReader(), luminance, size, size))
    }

    @Test fun decodeQrReturnsNullForBlankFrame() {
        val blank = ByteArray(128 * 128) { 255.toByte() }
        assertNull(decodeQr(QRCodeReader(), blank, 128, 128))
    }

    @Test fun chooseSizeBoundsResolutionAndMatchesAspectRatio() {
        val sizes = listOf(
            FrameSize(3840, 2160),
            FrameSize(1920, 1080),
            FrameSize(1280, 960),
            FrameSize(1280, 720),
            FrameSize(640, 480),
        )
        assertEquals(FrameSize(1920, 1080), chooseSize(sizes, 1920, 1080, targetRatio = 16.0 / 9.0))
        assertEquals(FrameSize(1280, 720), chooseSize(sizes, 1280, 960, targetRatio = 16.0 / 9.0))
        assertEquals(FrameSize(1280, 960), chooseSize(sizes, 1280, 960, targetRatio = 4.0 / 3.0))
        assertEquals(FrameSize(1280, 960), chooseSize(sizes, 1280, 960, targetRatio = null))
    }

    @Test fun chooseSizeFallsBackToSmallestWhenAllSizesExceedCap() {
        val sizes = listOf(FrameSize(4000, 3000), FrameSize(2560, 1440))
        assertEquals(FrameSize(2560, 1440), chooseSize(sizes, 1280, 960, targetRatio = 16.0 / 9.0))
        assertNull(chooseSize(emptyList(), 1280, 960))
    }

    @Test fun supportsContinuousPictureAfChecksAvailableModes() {
        assertTrue(supportsContinuousPictureAf(intArrayOf(
            CameraMetadata.CONTROL_AF_MODE_OFF,
            CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
        )))
        assertFalse(supportsContinuousPictureAf(intArrayOf(
            CameraMetadata.CONTROL_AF_MODE_OFF,
            CameraMetadata.CONTROL_AF_MODE_AUTO,
        )))
        assertFalse(supportsContinuousPictureAf(null))
    }
}
