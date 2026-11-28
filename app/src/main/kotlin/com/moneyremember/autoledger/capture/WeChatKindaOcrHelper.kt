package com.moneyremember.autoledger.capture

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.view.Display
import androidx.annotation.RequiresApi
import com.moneyremember.autoledger.BuildConfig
import com.moneyremember.engine.parser.OcrReadingOrderSorter
import com.moneyremember.engine.parser.OcrTextBox
import com.moneyremember.engine.parser.PositionedOcrLine
import com.moneyremember.engine.parser.PpOcrPostProcessor
import java.io.File
import java.nio.FloatBuffer
import java.util.Collections
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Surgical, strictly-whitelisted offline PaddleOCR PP-OCRv4 (Simplified Chinese) fallback
 * ONLY for WeChat Kinda payment-result Activities (`UIPageFragmentActivity`, `WalletOrderInfoNewUI`,
 * `RemittanceDetailUI`, `RemittanceBusiResultUI`) when WeChat's custom Kinda canvas exposes
 * zero/incomplete Accessibility text nodes.
 *
 * Key architecture guarantees:
 * 1. 100% local offline ONNX Runtime inference (`ch_PP-OCRv4_det_infer.onnx` + `ch_PP-OCRv4_rec_infer.onnx`).
 * 2. NEVER invoked on chat rooms (`LauncherUI` / `ChattingUI`), notifications, or non-whitelisted screens.
 * 3. Crops out top 7.0% (status bar + HyperOS Dynamic Island) and bottom 7.0% (system nav bar).
 * 4. Extracts models once to `noBackupFilesDir/ppocr/` and loads by file path (zero 15MB Dalvik ByteArray copy).
 * 5. Automatically closes both ONNX sessions after 60 seconds of idle time so background RAM overhead drops to 0 MB.
 * 6. Inference and idle-release run strictly serialized on the same single-thread ScheduledThreadPoolExecutor.
 */
class WeChatKindaOcrHelper {

    private val workerExecutor = ScheduledThreadPoolExecutor(1) { runnable ->
        Thread(runnable, "AutoLedger-PpOcr").apply { isDaemon = true }
    }.apply {
        removeOnCancelPolicy = true
    }

    private val inFlight = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    // Owned exclusively by workerExecutor thread
    private var detSession: OrtSession? = null
    private var recSession: OrtSession? = null
    private var detInputName: String = "x"
    private var recInputName: String = "x"
    private var dictionary: List<String>? = null
    private var idleReleaseFuture: ScheduledFuture<*>? = null

    @RequiresApi(Build.VERSION_CODES.R)
    fun captureAndRecognizeCropped(
        service: AccessibilityService,
        shouldContinueAfterShutter: () -> Boolean = { true },
        onResult: (List<PositionedOcrLine>) -> Unit,
        onSkippedOrFailed: (String) -> Unit = {}
    ) {
        if (closed.get()) {
            onSkippedOrFailed("closed")
            return
        }
        if (!inFlight.compareAndSet(false, true)) {
            onSkippedOrFailed("busy")
            return
        }

        val appContext = service.applicationContext
        try {
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                workerExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        var hwBitmap: Bitmap? = null
                        var softBitmap: Bitmap? = null
                        var croppedBitmap: Bitmap? = null
                        try {
                            val buffer = screenshot.hardwareBuffer
                            val colorSpace = screenshot.colorSpace
                            if (closed.get() || !shouldContinueAfterShutter()) {
                                runCatching { buffer.close() }
                                onSkippedOrFailed("window_changed_before_shutter")
                                return
                            }
                            hwBitmap = try {
                                Bitmap.wrapHardwareBuffer(buffer, colorSpace)
                            } finally {
                                runCatching { buffer.close() }
                            }
                            if (hwBitmap == null || hwBitmap.width < 100 || hwBitmap.height < 200) {
                                onSkippedOrFailed("empty_bitmap")
                                return
                            }

                            softBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                            hwBitmap.recycle()
                            hwBitmap = null

                            if (softBitmap == null) {
                                onSkippedOrFailed("copy_failed")
                                return
                            }

                            // Crop out top 7.0% (status bar + HyperOS Dynamic Island) & bottom 7.0% (nav bar)
                            // Keep top crop <= 7.0% so WeChat's "✓ 支付成功" header (~9-11%) is NEVER clipped!
                            val w = softBitmap.width
                            val h = softBitmap.height
                            val cropTop = (h * 0.070f).toInt().coerceIn(0, h / 4)
                            val cropBottom = (h * 0.93f).toInt().coerceIn(cropTop + 100, h)
                            val cropHeight = (cropBottom - cropTop).coerceAtLeast(100)

                            croppedBitmap = Bitmap.createBitmap(softBitmap, 0, cropTop, w, cropHeight)
                            softBitmap.recycle()
                            softBitmap = null

                            cancelIdleReleaseLocked()
                            val sortedLines = runPpOcrOnWorkerThread(appContext, croppedBitmap)
                            onResult(sortedLines)
                        } catch (e: Throwable) {
                            onSkippedOrFailed("ppocr_error:${e.javaClass.simpleName}:${e.message}")
                        } finally {
                            runCatching { hwBitmap?.recycle() }
                            runCatching { softBitmap?.recycle() }
                            runCatching { croppedBitmap?.recycle() }
                            scheduleIdleReleaseLocked()
                            inFlight.set(false)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        inFlight.set(false)
                        onSkippedOrFailed("takeScreenshot_failed:$errorCode")
                    }
                }
            )
        } catch (e: Throwable) {
            inFlight.set(false)
            onSkippedOrFailed("invoke_error:${e.message}")
        }
    }

    private fun runPpOcrOnWorkerThread(
        context: Context,
        croppedBitmap: Bitmap
    ): List<PositionedOcrLine> {
        if (closed.get()) return emptyList()
        ensureSessionsLoaded(context)
        val env = OrtEnvironment.getEnvironment()
        val det = detSession ?: return emptyList()
        val rec = recSession ?: return emptyList()
        val dict = dictionary ?: return emptyList()

        val origW = croppedBitmap.width
        val origH = croppedBitmap.height

        // Stage 1: DBNet text-line detection
        val detSpec = PpOcrPostProcessor.computeDetResizeSpec(origW, origH)
        var detBitmap: Bitmap? = null
        val detTensorData = try {
            detBitmap = if (detSpec.detWidth == origW && detSpec.detHeight == origH) {
                croppedBitmap
            } else {
                Bitmap.createScaledBitmap(croppedBitmap, detSpec.detWidth, detSpec.detHeight, true)
            }
            val detPixels = IntArray(detSpec.detWidth * detSpec.detHeight)
            detBitmap.getPixels(detPixels, 0, detSpec.detWidth, 0, 0, detSpec.detWidth, detSpec.detHeight)
            PpOcrPostProcessor.normalizeDetPixelsToBgrChw(detPixels, detSpec.detWidth, detSpec.detHeight)
        } finally {
            if (detBitmap != null && detBitmap !== croppedBitmap) {
                runCatching { detBitmap.recycle() }
            }
        }

        val regions = OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(detTensorData),
            longArrayOf(1L, 3L, detSpec.detHeight.toLong(), detSpec.detWidth.toLong())
        ).use { detInput ->
            det.run(Collections.singletonMap(detInputName, detInput)).use { detResult ->
                val outTensor = detResult[0] as OnnxTensor
                val outShape = outTensor.info.shape
                val outH = if (outShape.size >= 4) outShape[2].toInt() else detSpec.detHeight
                val outW = if (outShape.size >= 4) outShape[3].toInt() else detSpec.detWidth
                val fb = outTensor.floatBuffer
                val probMap = FloatArray(fb.remaining())
                fb.get(probMap)
                PpOcrPostProcessor.extractBoxesFromDbMap(
                    probMap = probMap,
                    detWidth = outW,
                    detHeight = outH,
                    origWidth = origW,
                    origHeight = origH
                )
            }
        }

        if (regions.isEmpty()) return emptyList()

        // Stage 2: PP-OCRv4 Simplified Chinese recognition on crisp full-resolution crops
        val boxes = ArrayList<OcrTextBox>(regions.size)
        for (region in regions) {
            if (closed.get()) break
            val cropW = region.right - region.left
            val cropH = region.bottom - region.top
            if (cropW < 4 || cropH < 4) continue

            val recW = PpOcrPostProcessor.computeRecWidth(cropW, cropH)
            val recH = PpOcrPostProcessor.REC_TARGET_HEIGHT

            var cropBmp: Bitmap? = null
            var recBmp: Bitmap? = null
            val recTensorData = try {
                cropBmp = Bitmap.createBitmap(croppedBitmap, region.left, region.top, cropW, cropH)
                recBmp = if (cropW == recW && cropH == recH) {
                    cropBmp
                } else {
                    Bitmap.createScaledBitmap(cropBmp, recW, recH, true)
                }
                val recPixels = IntArray(recW * recH)
                recBmp.getPixels(recPixels, 0, recW, 0, 0, recW, recH)
                PpOcrPostProcessor.normalizeRecPixelsToBgrChw(recPixels, recW, recH)
            } finally {
                if (recBmp != null && recBmp !== cropBmp) {
                    runCatching { recBmp.recycle() }
                }
                runCatching { cropBmp?.recycle() }
            }

            val decoded = OnnxTensor.createTensor(
                env,
                FloatBuffer.wrap(recTensorData),
                longArrayOf(1L, 3L, recH.toLong(), recW.toLong())
            ).use { recInput ->
                rec.run(Collections.singletonMap(recInputName, recInput)).use { recResult ->
                    val outTensor = recResult[0] as OnnxTensor
                    val outShape = outTensor.info.shape
                    if (outShape.size < 3) return@use null
                    val timeSteps = outShape[1].toInt()
                    val numClasses = outShape[2].toInt()
                    val fb = outTensor.floatBuffer
                    val flatLogits = FloatArray(fb.remaining())
                    fb.get(flatLogits)
                    PpOcrPostProcessor.decodeCtcGreedy(flatLogits, timeSteps, numClasses, dict)
                }
            }

            if (decoded != null && decoded.text.isNotEmpty() && decoded.confidence >= MIN_REC_CONFIDENCE) {
                boxes.add(
                    OcrTextBox(
                        text = decoded.text,
                        left = region.left,
                        top = region.top,
                        right = region.right,
                        bottom = region.bottom
                    )
                )
            }
        }

        return OcrReadingOrderSorter.sortToPositionedLines(boxes, origH)
    }

    private fun ensureSessionsLoaded(context: Context) {
        if (detSession != null && recSession != null && dictionary != null) return

        val (detFile, recFile) = ensureModelsExtracted(context)
        val env = OrtEnvironment.getEnvironment()
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)

        if (detSession == null) {
            OrtSession.SessionOptions().use { opts ->
                opts.setIntraOpNumThreads(threads)
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                val session = env.createSession(detFile.absolutePath, opts)
                detInputName = session.inputNames.firstOrNull() ?: "x"
                detSession = session
            }
        }

        if (recSession == null) {
            OrtSession.SessionOptions().use { opts ->
                opts.setIntraOpNumThreads(threads)
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                val session = env.createSession(recFile.absolutePath, opts)
                recInputName = session.inputNames.firstOrNull() ?: "x"
                recSession = session
                if (dictionary == null) {
                    val embedded = runCatching { session.metadata.customMetadata["character"] }.getOrNull()
                    dictionary = if (!embedded.isNullOrBlank()) {
                        PpOcrPostProcessor.parseCharacterDictionary(embedded)
                    } else {
                        context.assets.open(ASSET_KEYS_PATH).bufferedReader(Charsets.UTF_8).use { reader ->
                            PpOcrPostProcessor.parseCharacterDictionary(reader.readText())
                        }
                    }
                }
            }
        }
    }

    private fun ensureModelsExtracted(context: Context): Pair<File, File> {
        val dir = File(context.noBackupFilesDir, "ppocr_v4").apply { mkdirs() }
        val detFile = File(dir, DET_MODEL_FILE)
        val recFile = File(dir, REC_MODEL_FILE)
        val versionMarker = File(dir, "model_version.txt")
        val expectedMarker = "${BuildConfig.VERSION_CODE}|$DET_MODEL_FILE|$REC_MODEL_FILE"

        val cacheValid = versionMarker.exists() &&
            runCatching { versionMarker.readText().trim() == expectedMarker }.getOrDefault(false) &&
            detFile.exists() && detFile.length() > 1_000_000L &&
            recFile.exists() && recFile.length() > 1_000_000L

        if (!cacheValid) {
            extractAssetAtomically(context, "$ASSET_DIR/$DET_MODEL_FILE", detFile)
            extractAssetAtomically(context, "$ASSET_DIR/$REC_MODEL_FILE", recFile)
            runCatching { versionMarker.writeText(expectedMarker) }
        }
        return detFile to recFile
    }

    private fun extractAssetAtomically(context: Context, assetPath: String, destFile: File) {
        val tmpFile = File(destFile.parentFile, "${destFile.name}.tmp")
        context.assets.open(assetPath).use { input ->
            tmpFile.outputStream().use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        }
        if (destFile.exists()) {
            destFile.delete()
        }
        if (!tmpFile.renameTo(destFile)) {
            tmpFile.copyTo(destFile, overwrite = true)
            tmpFile.delete()
        }
    }

    private fun cancelIdleReleaseLocked() {
        idleReleaseFuture?.cancel(false)
        idleReleaseFuture = null
    }

    private fun scheduleIdleReleaseLocked() {
        cancelIdleReleaseLocked()
        if (closed.get() || workerExecutor.isShutdown) return
        if (detSession == null && recSession == null) return
        idleReleaseFuture = runCatching {
            workerExecutor.schedule(
                { releaseSessionsOnWorkerThread() },
                IDLE_RELEASE_SECONDS,
                TimeUnit.SECONDS
            )
        }.getOrNull()
    }

    private fun releaseSessionsOnWorkerThread() {
        idleReleaseFuture = null
        runCatching { detSession?.close() }
        runCatching { recSession?.close() }
        detSession = null
        recSession = null
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching {
            workerExecutor.execute {
                cancelIdleReleaseLocked()
                releaseSessionsOnWorkerThread()
            }
            workerExecutor.shutdown()
        }
    }

    companion object {
        private const val ASSET_DIR = "ppocr"
        private const val DET_MODEL_FILE = "ch_PP-OCRv4_det_infer.onnx"
        private const val REC_MODEL_FILE = "ch_PP-OCRv4_rec_infer.onnx"
        private const val ASSET_KEYS_PATH = "$ASSET_DIR/ppocr_keys_v1.txt"
        private const val MIN_REC_CONFIDENCE = 0.50f
        private const val IDLE_RELEASE_SECONDS = 60L
    }
}
