package dev.steenbakker.mobile_scanner.bench

import android.app.Activity
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.Image
import android.util.Log
import androidx.camera.core.ExperimentalGetImage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import dev.steenbakker.mobile_scanner.DeviceOrientationListener
import dev.steenbakker.mobile_scanner.MobileScanner
import dev.steenbakker.mobile_scanner.objects.DetectionSpeed
import dev.steenbakker.mobile_scanner.utils.InvertedFrameBuilder
import io.flutter.view.TextureRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.lang.reflect.Field
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.floor

/**
 * Fork: the plugin's real analyzer ([MobileScanner.captureOutput]) on real YUV_420_888 frames ([YuvFrameSource]) with
 * the real ML Kit detector: what is read and how long each analyzed frame takes, from handing the frame over to the
 * analyzer closing it, in three modes:
 *
 * - NORMAL_ONLY: upstream's default (no inversion).
 * - ALTERNATE: the fork's alternateInvertedFrames (normal, inverted, normal, ...).
 * - UPSTREAM_INVERT: upstream's invertImage (every frame inverted, through a Bitmap).
 *
 * The corpus is not in the repository: `-Pdev.steenbakker.mobile_scanner.benchCorpus=<dir with manifest.json>`; without
 * it the test is skipped. Results: analyzerbench.json in the test app's external files dir, and logcat (tag MSBENCH).
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
@OptIn(ExperimentalGetImage::class)
class AnalyzerBenchmark {
    private val assets: AssetManager = InstrumentationRegistry.getInstrumentation().context.assets

    private enum class Mode { NORMAL_ONLY, ALTERNATE, UPSTREAM_INVERT }

    private class Analyzed(val ms: Double, val values: List<String>)

    /** What the analyzer published for the frame being analyzed. */
    @Volatile
    private var published: List<String> = emptyList()

    private val repeats: Int = InstrumentationRegistry.getArguments().getString("repeats")?.toInt() ?: 3

    @Test
    fun benchmark() {
        assumeTrue("No corpus: pass -Pdev.steenbakker.mobile_scanner.benchCorpus", assets.list("")?.contains("manifest.json") == true)
        val manifest: JSONObject = JSONObject(readText("manifest.json"))
        val width: Int = manifest.getInt("width")
        val height: Int = manifest.getInt("height")
        val rotation: Int = manifest.getInt("rotationDegrees")
        val scanner: MobileScanner = createScanner()
        val results: JSONObject = JSONObject()
        results.put("device", android.os.Build.MODEL + " API " + android.os.Build.VERSION.SDK_INT)
        results.put("branch", "rebase/upstream-7.5")

        YuvFrameSource(width, height).use { source: YuvFrameSource ->
            val statics: JSONArray = manifest.getJSONArray("static")
            val warm: ByteArray = decodeLuma(statics.getJSONObject(0).getString("file"), width, height)
            for (mode: Mode in Mode.values()) {
                configure(scanner, mode)
                repeat(4) { analyze(scanner, source, warm, rotation) }
            }

            // 1. Every static frame: read or not, and ms per analyzed frame. ALTERNATE analyzes the frame twice (its
            //    normal and its inverted turn), as the camera would on two consecutive frames of a still scene.
            val staticRows: JSONArray = JSONArray()
            for (i: Int in 0 until statics.length()) {
                val entry: JSONObject = statics.getJSONObject(i)
                val expected: String = entry.getString("expected")
                val luma: ByteArray = decodeLuma(entry.getString("file"), width, height)
                val row: JSONObject = JSONObject()
                    .put("file", entry.getString("file")).put("id", entry.getString("id"))
                    .put("condition", entry.getString("condition")).put("inverted", entry.getBoolean("inverted"))
                    .put("bcid", entry.getString("bcid"))
                for (mode: Mode in Mode.values()) {
                    val turns: Int = if (mode == Mode.ALTERNATE) 2 else 1
                    val reads: MutableList<Boolean> = mutableListOf()
                    val times: MutableList<Double> = mutableListOf()
                    val turnReads: BooleanArray = BooleanArray(turns)
                    for (attempt: Int in 0 until repeats) {
                        configure(scanner, mode)
                        var read: Boolean = false
                        for (turn: Int in 0 until turns) {
                            val analyzed: Analyzed = analyze(scanner, source, luma, rotation)
                            times.add(analyzed.ms)
                            val turnRead: Boolean = analyzed.values.any { value: String -> normalise(value) == expected }
                            if (attempt == 0) turnReads[turn] = turnRead
                            read = read || turnRead
                        }
                        reads.add(read)
                    }
                    val result: JSONObject = JSONObject()
                        .put("read", reads.first())
                        .put("readEveryRun", reads.all { r: Boolean -> r })
                        .put("msPerAnalyzedFrame", median(times))
                    if (mode == Mode.ALTERNATE) {
                        result.put("readOnNormalTurn", turnReads[0]).put("readOnInvertedTurn", turnReads[1])
                    }
                    row.put(mode.name, result)
                }
                staticRows.put(row)
                Log.i(TAG, "static ${entry.getString("file")}: " + Mode.values().joinToString(" ") { mode: Mode ->
                    val r: JSONObject = row.getJSONObject(mode.name)
                    "${mode.name}=${if (r.getBoolean("read")) "READ" else "miss"}/${"%.1f".format(r.getDouble("msPerAnalyzedFrame"))}ms"
                })
            }
            results.put("static", staticRows)

            // 2. A camera at 30 fps: the analyzer takes the newest frame each time it is free (KEEP_ONLY_LATEST). Time
            //    to the first read and frames analyzed per second.
            val sequences: JSONArray = manifest.getJSONArray("sequences")
            val live: JSONArray = JSONArray()
            for (s: Int in 0 until sequences.length()) {
                val sequence: JSONObject = sequences.getJSONObject(s)
                val files: JSONArray = sequence.getJSONArray("frames")
                val lumas: List<ByteArray> = (0 until files.length()).map { f: Int -> decodeLuma(files.getString(f), width, height) }
                for (mode: Mode in Mode.values()) {
                    for (attempt: Int in 0 until repeats) {
                        configure(scanner, mode)
                        val outcome: JSONObject = simulateLive(scanner, source, lumas, rotation, sequence.getString("expected"), sequence.getInt("fps"))
                        outcome.put("sequence", sequence.getString("id")).put("mode", mode.name).put("attempt", attempt)
                        live.put(outcome)
                        Log.i(TAG, "live ${sequence.getString("id")} [${mode.name}] #$attempt: $outcome")
                    }
                }
            }
            results.put("live", live)
        }

        val out: File = File(InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null), "analyzerbench.json")
        out.writeText(results.toString(1))
        Log.i(TAG, "written ${out.absolutePath}")
    }

    private fun simulateLive(
        scanner: MobileScanner,
        source: YuvFrameSource,
        lumas: List<ByteArray>,
        rotation: Int,
        expected: String,
        fps: Int,
    ): JSONObject {
        val periodMs: Double = 1000.0 / fps
        var clockMs: Double = 0.0
        var lastIndex: Int = -1
        var analyzedCount: Int = 0
        var busyMs: Double = 0.0
        var firstReadMs: Double = -1.0
        while (clockMs < LIVE_LIMIT_MS) {
            var index: Int = floor(clockMs / periodMs).toInt()
            if (index <= lastIndex) {
                index = lastIndex + 1
                clockMs = index * periodMs
            }
            lastIndex = index
            val analyzed: Analyzed = analyze(scanner, source, lumas[minOf(index, lumas.size - 1)], rotation)
            clockMs += analyzed.ms
            busyMs += analyzed.ms
            analyzedCount += 1
            if (analyzed.values.any { value: String -> normalise(value) == expected }) {
                firstReadMs = clockMs
                break
            }
        }
        return JSONObject()
            .put("firstReadMs", firstReadMs)
            .put("framesAnalyzed", analyzedCount)
            .put("msPerAnalyzedFrame", busyMs / analyzedCount)
            .put("analyzedPerSecond", analyzedCount * 1000.0 / clockMs.coerceAtLeast(1.0))
    }

    /** One frame through the analyzer: from handing it over until the analyzer closes it. */
    private fun analyze(scanner: MobileScanner, source: YuvFrameSource, luma: ByteArray, rotation: Int): Analyzed {
        val image: Image = source.frame(luma)
        val closed: CountDownLatch = CountDownLatch(1)
        published = emptyList()
        val t0: Long = System.nanoTime()
        scanner.captureOutput.analyze(MediaImageProxy(image, rotation) { closed.countDown() })
        check(closed.await(10, TimeUnit.SECONDS)) { "The analyzer never closed the frame" }
        val t1: Long = System.nanoTime()
        return Analyzed((t1 - t0) / 1e6, published)
    }

    private fun createScanner(): MobileScanner {
        var activity: Activity? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync { activity = Activity() }
        val textures: TextureRegistry = Proxy.newProxyInstance(
            TextureRegistry::class.java.classLoader, arrayOf(TextureRegistry::class.java),
        ) { _, _, _ -> null } as TextureRegistry
        val scanner: MobileScanner = MobileScanner(
            activity!!,
            textures,
            { barcodes: List<Map<String, Any?>>, _: ByteArray?, _: Int?, _: Int? ->
                published = barcodes.mapNotNull { barcode: Map<String, Any?> -> barcode["rawValue"] as String? }
            },
            { error: String -> Log.w(TAG, "analyzer error: $error") },
            DeviceOrientationListener(activity!!),
            { options: BarcodeScannerOptions? -> MobileScanner.defaultBarcodeScannerFactory(options) },
        )
        scanner.scanner = BarcodeScanning.getClient()
        // Every frame's codes are published, not only new ones, so each frame's read counts.
        field("detectionSpeed").set(scanner, DetectionSpeed.UNRESTRICTED)
        return scanner
    }

    /**
     * Sets the analyzer up as start() does for [mode]. The inverted-frame buffer is kept, as in one camera session (a new
     * session makes a new one): otherwise every static frame would pay for allocating it.
     */
    private fun configure(scanner: MobileScanner, mode: Mode) {
        field("invertImage").set(scanner, mode == Mode.UPSTREAM_INVERT)
        val builder: InvertedFrameBuilder = scanner.invertedFrameBuilder
        scanner.resetFrameAlternation(mode == Mode.ALTERNATE)
        scanner.invertedFrameBuilder = builder
    }

    private fun field(name: String): Field = MobileScanner::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun normalise(value: String): String =
        value.replace("\u001D", "").removePrefix("]C1").removePrefix("]d2").removePrefix("]e0")

    private fun decodeLuma(file: String, width: Int, height: Int): ByteArray {
        val stream: InputStream = assets.open(file)
        val bitmap: Bitmap = stream.use { input: InputStream -> BitmapFactory.decodeStream(input) }
        check(bitmap.width == width && bitmap.height == height) { "$file is ${bitmap.width}x${bitmap.height}" }
        val pixels: IntArray = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        bitmap.recycle()
        // Grey frames: R = G = B = luminance.
        return ByteArray(width * height) { index: Int -> (pixels[index] shr 16 and 0xFF).toByte() }
    }

    private fun readText(file: String): String = assets.open(file).bufferedReader().use { reader: BufferedReader -> reader.readText() }

    private fun median(values: List<Double>): Double {
        val sorted: List<Double> = values.sorted()
        return if (sorted.size % 2 == 1) sorted[sorted.size / 2] else (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2
    }

    companion object {
        private const val TAG: String = "MSBENCH"
        private const val LIVE_LIMIT_MS: Double = 4000.0
    }
}
