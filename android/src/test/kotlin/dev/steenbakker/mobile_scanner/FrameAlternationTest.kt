package dev.steenbakker.mobile_scanner

import android.app.Activity
import android.media.Image
import androidx.camera.core.ImageInfo
import androidx.camera.core.ImageProxy
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import dev.steenbakker.mobile_scanner.utils.InvertedFrameBuilder
import io.flutter.view.TextureRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

/**
 * The fork's alternation (alternateInvertedFrames): normal, inverted, normal, ... on the analyzed frames, the inverted
 * ones built from the Y plane by [InvertedFrameBuilder], the normal ones as upstream builds them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class FrameAlternationTest {
    /** Which way each analyzed frame went: "normal" or "inverted". */
    private val paths: MutableList<String> = mutableListOf()

    private val normalInput: InputImage = Mockito.mock(InputImage::class.java)
    private val invertedInput: InputImage = Mockito.mock(InputImage::class.java)

    private fun createMobileScanner(): MobileScanner {
        val barcodeScanner: BarcodeScanner = Mockito.mock(BarcodeScanner::class.java)
        @Suppress("UNCHECKED_CAST")
        val task: Task<List<Barcode>> = Mockito.mock(Task::class.java) as Task<List<Barcode>>
        Mockito.`when`(barcodeScanner.process(Mockito.any(InputImage::class.java))).thenReturn(task)
        Mockito.`when`(task.addOnSuccessListener(Mockito.any(Executor::class.java), Mockito.any())).thenReturn(task)
        Mockito.`when`(task.addOnFailureListener(Mockito.any(Executor::class.java), Mockito.any())).thenReturn(task)
        Mockito.`when`(task.addOnCanceledListener(Mockito.any(Executor::class.java), Mockito.any())).thenReturn(task)

        return MobileScanner(
            Mockito.mock(Activity::class.java),
            Mockito.mock(TextureRegistry::class.java),
            { _: List<Map<String, Any?>>, _: ByteArray?, _: Int?, _: Int? -> },
            { _: String -> },
            Mockito.mock(DeviceOrientationListener::class.java),
            { _: BarcodeScannerOptions? -> barcodeScanner },
            { _: Image, _: Int ->
                paths.add("normal")
                normalInput
            },
        ).also { scanner: MobileScanner -> scanner.scanner = barcodeScanner }
    }

    /** Mockito.any for a Kotlin parameter that is not nullable: the matcher, without Kotlin's null check on its null. */
    private fun <T> anyOf(type: Class<T>): T {
        Mockito.any(type)
        @Suppress("UNCHECKED_CAST")
        return null as T
    }

    private fun mockBuilder(): InvertedFrameBuilder {
        val builder: InvertedFrameBuilder = Mockito.mock(InvertedFrameBuilder::class.java)
        Mockito.`when`(builder.build(anyOf(Image::class.java), Mockito.anyInt())).thenAnswer {
            paths.add("inverted")
            invertedInput
        }
        return builder
    }

    private fun frame(): ImageProxy {
        val imageInfo: ImageInfo = Mockito.mock(ImageInfo::class.java)
        Mockito.`when`(imageInfo.rotationDegrees).thenReturn(90)
        val proxy: ImageProxy = Mockito.mock(ImageProxy::class.java)
        Mockito.`when`(proxy.image).thenReturn(Mockito.mock(Image::class.java))
        Mockito.`when`(proxy.imageInfo).thenReturn(imageInfo)
        return proxy
    }

    @Test
    fun alternateInvertedFrames_alternatesNormalAndInverted_startingNormal() {
        val mobileScanner: MobileScanner = createMobileScanner()
        mobileScanner.resetFrameAlternation(true)
        mobileScanner.invertedFrameBuilder = mockBuilder()

        repeat(5) { mobileScanner.captureOutput.analyze(frame()) }

        assertEquals(listOf("normal", "inverted", "normal", "inverted", "normal"), paths)
    }

    @Test
    fun alternateInvertedFramesOff_everyFrameIsNormal() {
        val mobileScanner: MobileScanner = createMobileScanner()
        mobileScanner.resetFrameAlternation(false)
        mobileScanner.invertedFrameBuilder = mockBuilder()

        repeat(4) { mobileScanner.captureOutput.analyze(frame()) }

        assertEquals(listOf("normal", "normal", "normal", "normal"), paths)
    }

    @Test
    fun aNewSession_startsOnANormalFrame_withANewBuffer() {
        val mobileScanner: MobileScanner = createMobileScanner()
        mobileScanner.resetFrameAlternation(true)
        mobileScanner.invertedFrameBuilder = mockBuilder()
        mobileScanner.captureOutput.analyze(frame()) // normal; the next one would be inverted
        val previousBuilder: InvertedFrameBuilder = mobileScanner.invertedFrameBuilder

        mobileScanner.resetFrameAlternation(true)
        assertNotSame(previousBuilder, mobileScanner.invertedFrameBuilder)
        mobileScanner.invertedFrameBuilder = mockBuilder()
        repeat(2) { mobileScanner.captureOutput.analyze(frame()) }

        assertEquals(listOf("normal", "normal", "inverted"), paths)
    }

    @Test
    fun theInvertedFrame_goesToMlKit_withTheFramesRotation() {
        val mobileScanner: MobileScanner = createMobileScanner()
        mobileScanner.resetFrameAlternation(true)
        val builder: InvertedFrameBuilder = mockBuilder()
        mobileScanner.invertedFrameBuilder = builder

        repeat(2) { mobileScanner.captureOutput.analyze(frame()) }

        Mockito.verify(builder).build(anyOf(Image::class.java), Mockito.eq(90))
        Mockito.verify(mobileScanner.scanner!!).process(invertedInput)
        Mockito.verify(mobileScanner.scanner!!).process(normalInput)
    }
}
