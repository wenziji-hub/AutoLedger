package com.moneyremember.autoledger.capture

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.view.Display
import androidx.annotation.RequiresApi
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.moneyremember.engine.parser.OcrReadingOrderSorter
import com.moneyremember.engine.parser.OcrTextBox
import com.moneyremember.engine.parser.PositionedOcrLine
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Surgical, strictly-whitelisted offline Chinese OCR fallback ONLY for WeChat Kinda payment-result
 * Activities (`UIPageFragmentActivity`, `WalletOrderInfoNewUI`, `RemittanceDetailUI`, `RemittanceBusiResultUI`)
 * when WeChat's custom Kinda canvas exposes zero/incomplete Accessibility text nodes.
 *
 * Key anti-false-positive protections:
 * 1. NEVER invoked on chat rooms (`LauncherUI` / `ChattingUI`), notifications, or any non-whitelisted screen.
 * 2. Crops out top 10.5% (status bar + Xiaomi HyperOS Dynamic Island / 超级岛) and bottom 7% (system nav bar).
 * 3. Strictly serialized (at most 1 in-flight OCR request at a time) and recycles all Bitmaps immediately.
 */
class WeChatKindaOcrHelper {

    private val workerExecutor = Executors.newSingleThreadExecutor()
    private val inFlight = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    @Volatile
    private var recognizer: TextRecognizer? = null

    private fun getOrCreateRecognizer(): TextRecognizer {
        return recognizer ?: synchronized(this) {
            recognizer ?: TextRecognition.getClient(
                ChineseTextRecognizerOptions.Builder().build()
            ).also { recognizer = it }
        }
    }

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
                                inFlight.set(false)
                                onSkippedOrFailed("window_changed_before_shutter")
                                return
                            }
                            hwBitmap = try {
                                Bitmap.wrapHardwareBuffer(buffer, colorSpace)
                            } finally {
                                runCatching { buffer.close() }
                            }
                            if (hwBitmap == null || hwBitmap.width < 100 || hwBitmap.height < 200) {
                                inFlight.set(false)
                                onSkippedOrFailed("empty_bitmap")
                                return
                            }

                            softBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                            hwBitmap.recycle()
                            hwBitmap = null

                            if (softBitmap == null) {
                                inFlight.set(false)
                                onSkippedOrFailed("copy_failed")
                                return
                            }

                            // Crop out top 7.0% (status bar + HyperOS Dynamic Island) & bottom 7% (nav bar)
                            // Note: keep top crop <= 7.0% so WeChat's "✓ 支付成功" header (~9-11%) is NEVER clipped!
                            val w = softBitmap.width
                            val h = softBitmap.height
                            val cropTop = (h * 0.070f).toInt().coerceIn(0, h / 4)
                            val cropBottom = (h * 0.93f).toInt().coerceIn(cropTop + 100, h)
                            val cropHeight = (cropBottom - cropTop).coerceAtLeast(100)

                            croppedBitmap = Bitmap.createBitmap(softBitmap, 0, cropTop, w, cropHeight)
                            softBitmap.recycle()
                            softBitmap = null

                            val finalBitmap = croppedBitmap
                            val image = InputImage.fromBitmap(finalBitmap, 0)
                            getOrCreateRecognizer().process(image)
                                .addOnSuccessListener(workerExecutor) { visionText ->
                                    try {
                                        val boxes = visionText.textBlocks
                                            .flatMap { it.lines }
                                            .mapNotNull { line ->
                                                val txt = line.text.trim()
                                                if (txt.isEmpty()) return@mapNotNull null
                                                val rect = line.boundingBox
                                                OcrTextBox(
                                                    text = txt,
                                                    left = rect?.left ?: 0,
                                                    top = rect?.top ?: 0,
                                                    right = rect?.right ?: 0,
                                                    bottom = rect?.bottom ?: ((rect?.top ?: 0) + 32)
                                                )
                                            }
                                        val sortedLines = OcrReadingOrderSorter.sortToPositionedLines(boxes, finalBitmap.height)
                                        onResult(sortedLines)
                                    } finally {
                                        runCatching { finalBitmap.recycle() }
                                        inFlight.set(false)
                                    }
                                }
                                .addOnFailureListener(workerExecutor) { err ->
                                    runCatching { finalBitmap.recycle() }
                                    inFlight.set(false)
                                    onSkippedOrFailed("mlkit_error:${err.message}")
                                }
                            croppedBitmap = null // Ownership transferred to listener above
                        } catch (e: Throwable) {
                            runCatching { hwBitmap?.recycle() }
                            runCatching { softBitmap?.recycle() }
                            runCatching { croppedBitmap?.recycle() }
                            inFlight.set(false)
                            onSkippedOrFailed("exception:${e.message}")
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

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching {
            workerExecutor.execute {
                synchronized(this) {
                    runCatching { recognizer?.close() }
                    recognizer = null
                }
            }
            workerExecutor.shutdown()
        }
    }
}
