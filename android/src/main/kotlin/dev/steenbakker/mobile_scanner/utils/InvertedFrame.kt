package dev.steenbakker.mobile_scanner.utils

import android.media.Image
import com.google.mlkit.vision.common.InputImage
import java.nio.ByteBuffer

/**
 * Builds the colour-inverted copy of a camera frame that ML Kit reads, so white-on-black codes (e.g. laser-marked
 * DataMatrix) are found too.
 *
 * ML Kit's barcode detector only looks at the frame's luminance. Inverting the colours of the RGB frame, as this plugin
 * did before (YUV -> NV21 -> JPEG -> Bitmap -> ColorMatrix -> Bitmap -> ML Kit), hands it a luminance of 255 - Y. This
 * builds that directly from the Y plane, as NV21 with neutral chroma: no JPEG round trip, no Bitmap, and no allocation
 * per frame once the buffer exists.
 *
 * The buffer is reused for every inverted frame, so ML Kit must be done with one before the next is built. The
 * analyzer guarantees it: it closes a frame only once ML Kit's task for it has completed, and CameraX
 * (STRATEGY_KEEP_ONLY_LATEST) hands over no new frame before that. Not thread-safe: one instance per analyzer.
 */
class InvertedFrameBuilder {
    private var nv21: ByteArray = ByteArray(0)

    /** The inverted copy of [image] (YUV_420_888), as ML Kit input with the frame's [rotationDegrees]. */
    fun build(image: Image, rotationDegrees: Int): InputImage {
        val width: Int = image.width
        val height: Int = image.height
        val lumaSize: Int = width * height
        val size: Int = lumaSize + 2 * ((width + 1) / 2) * ((height + 1) / 2)
        if (nv21.size != size) {
            nv21 = ByteArray(size)
            // Neutral chroma: grey. ML Kit ignores it, it only keeps the NV21 frame well formed.
            nv21.fill(NEUTRAL_CHROMA, lumaSize, size)
        }

        val luma: Image.Plane = image.planes[0]
        copyInvertedLuma(luma.buffer, luma.rowStride, width, height, nv21)

        return InputImage.fromByteArray(nv21, width, height, rotationDegrees, InputImage.IMAGE_FORMAT_NV21)
    }

    companion object {
        private const val NEUTRAL_CHROMA: Byte = 0x80.toByte()

        /**
         * Copies a Y plane ([rowStride] >= [width], pixel stride 1, as YUV_420_888 guarantees for Y) into the first
         * `width * height` bytes of [destination], packed, as 255 - Y.
         */
        fun copyInvertedLuma(source: ByteBuffer, rowStride: Int, width: Int, height: Int, destination: ByteArray) {
            val plane: ByteBuffer = source.duplicate()
            if (rowStride == width) {
                plane.position(0)
                plane.get(destination, 0, width * height)
            } else {
                for (row: Int in 0 until height) {
                    plane.position(row * rowStride)
                    plane.get(destination, row * width, width)
                }
            }
            // 255 - y == y xor 0xFF for a byte. A plain counted loop over a ByteArray, which ART compiles to SIMD.
            val end: Int = width * height
            for (index: Int in 0 until end) {
                destination[index] = destination[index].toInt().inv().toByte()
            }
        }
    }
}
