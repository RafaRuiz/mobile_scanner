package dev.steenbakker.mobile_scanner.bench

import android.graphics.ImageFormat
import android.graphics.Rect
import android.media.Image
import android.media.ImageReader
import android.media.ImageWriter
import android.os.Handler
import android.os.HandlerThread
import androidx.camera.core.ImageInfo
import androidx.camera.core.ImageProxy
import androidx.camera.core.impl.TagBundle
import androidx.camera.core.impl.utils.ExifData
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Real YUV_420_888 [Image]s, as a camera hands them to an ImageAnalysis analyzer: written through an [ImageWriter]
 * into an [ImageReader], so plane layout, strides and buffers are the platform's, not a fake. Needs API 29.
 */
class YuvFrameSource(private val width: Int, private val height: Int) : AutoCloseable {
    private val thread: HandlerThread = HandlerThread("bench-frames").apply { start() }
    private val handler: Handler = Handler(thread.looper)
    private val reader: ImageReader = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, MAX_IMAGES)
    private val writer: ImageWriter = ImageWriter.newInstance(reader.surface, MAX_IMAGES, ImageFormat.YUV_420_888)
    private val delivered: LinkedBlockingQueue<Image> = LinkedBlockingQueue<Image>()

    init {
        reader.setOnImageAvailableListener({ source: ImageReader ->
            val image: Image? = source.acquireNextImage()
            if (image != null) {
                delivered.put(image)
            }
        }, handler)
    }

    /** A frame whose luminance is [luma] (packed, width * height) and whose chroma is neutral. The caller closes it. */
    fun frame(luma: ByteArray): Image {
        val input: Image = writer.dequeueInputImage()
        val planes: Array<Image.Plane> = input.planes
        val y: Image.Plane = planes[0]
        val yBuffer: ByteBuffer = y.buffer
        for (row: Int in 0 until height) {
            yBuffer.position(row * y.rowStride)
            yBuffer.put(luma, row * width, width)
        }
        for (index: Int in 1..2) {
            val chroma: ByteBuffer = planes[index].buffer
            chroma.position(0)
            val neutral: ByteArray = ByteArray(chroma.remaining()) { 0x80.toByte() }
            chroma.put(neutral)
        }
        writer.queueInputImage(input)
        return delivered.poll(5, TimeUnit.SECONDS) ?: throw IllegalStateException("No frame from the ImageReader")
    }

    override fun close() {
        writer.close()
        reader.close()
        thread.quitSafely()
    }

    companion object {
        private const val MAX_IMAGES: Int = 3
    }
}

/**
 * The [ImageProxy] CameraX would wrap around [image], for the analyzer and `ImageProxy.toBitmap()`. Written against
 * CameraX 1.7, whose ImageProxy extends the Kotlin `ImageWrapper` (properties, not getters). [onClose] runs once the
 * frame is closed, which the analyzer does when it is done with it.
 */
class MediaImageProxy(
    private val image: Image,
    private val frameRotation: Int,
    private val onClose: () -> Unit = {},
) : ImageProxy {
    private var crop: Rect = Rect(0, 0, image.width, image.height)

    override fun close() {
        image.close()
        onClose()
    }

    override val cropRect: Rect
        get() = crop

    override fun setCropRect(rect: Rect?) {
        crop = rect ?: Rect(0, 0, image.width, image.height)
    }

    override val format: Int
        get() = image.format

    override val height: Int
        get() = image.height

    override val width: Int
        get() = image.width

    override val timestamp: Long
        get() = image.timestamp

    override fun getPlanes(): Array<ImageProxy.PlaneProxy> = image.planes.map { plane: Image.Plane ->
        object : ImageProxy.PlaneProxy {
            override val rowStride: Int
                get() = plane.rowStride
            override val pixelStride: Int
                get() = plane.pixelStride
            override val buffer: ByteBuffer
                get() = plane.buffer
        }
    }.toTypedArray()

    override fun getImageInfo(): ImageInfo = object : ImageInfo {
        override fun getTagBundle(): TagBundle = TagBundle.emptyBundle()
        override fun getTimestamp(): Long = image.timestamp
        override fun getRotationDegrees(): Int = frameRotation
        override fun populateExifData(exifBuilder: ExifData.Builder) {}
    }

    override fun getImage(): Image = image
}
