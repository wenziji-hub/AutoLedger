package com.moneyremember.engine

import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.RawAccessibilityEvent
import com.moneyremember.engine.model.TransactionType
import com.moneyremember.engine.parser.AccessibilityScreenParser
import com.moneyremember.engine.parser.OcrReadingOrderSorter
import com.moneyremember.engine.parser.OcrTextBox
import com.moneyremember.engine.parser.PpOcrPostProcessor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId

class PpOcrPostProcessorTest {

    @Test
    fun `det resize rounds to multiples of 32 and caps longest side at 960`() {
        val spec = PpOcrPostProcessor.computeDetResizeSpec(1080, 2064)
        assertEquals(0, spec.detWidth % 32)
        assertEquals(0, spec.detHeight % 32)
        assertEquals(960, spec.detHeight)
        assertEquals(512, spec.detWidth)

        // Small image is not upscaled beyond nearest 32
        val small = PpOcrPostProcessor.computeDetResizeSpec(320, 128)
        assertEquals(320, small.detWidth)
        assertEquals(128, small.detHeight)
    }

    @Test
    fun `BGR CHW normalization matches PaddleOCR det and rec channel contracts`() {
        // ARGB pixel: R=255, G=128, B=0 -> BGR channel 0=B(0), channel 1=G(128), channel 2=R(255)
        val px = (0xFF shl 24) or (255 shl 16) or (128 shl 8) or 0
        val det = PpOcrPostProcessor.normalizeDetPixelsToBgrChw(intArrayOf(px), 1, 1)
        assertEquals(3, det.size)
        assertEquals((0f - 0.485f) / 0.229f, det[0], 1e-4f)
        assertEquals((128f / 255f - 0.456f) / 0.224f, det[1], 1e-4f)
        assertEquals((1f - 0.406f) / 0.225f, det[2], 1e-4f)

        val rec = PpOcrPostProcessor.normalizeRecPixelsToBgrChw(intArrayOf(px), 1, 1)
        assertEquals(-1f, rec[0], 1e-4f)
        assertEquals(128f / 127.5f - 1f, rec[1], 1e-4f)
        assertEquals(1f, rec[2], 1e-4f)
    }

    @Test
    fun `DBNet connected-component extraction applies unclip expansion and filters noise`() {
        val detW = 128
        val detH = 128
        val prob = FloatArray(detW * detH)
        // Draw a 40x10 text kernel at x=[20..59], y=[30..39] with prob=0.9
        for (y in 30..39) {
            for (x in 20..59) {
                prob[y * detW + x] = 0.9f
            }
        }
        // Draw tiny 2x2 noise dot that must be filtered out
        prob[5 * detW + 5] = 0.95f
        prob[5 * detW + 6] = 0.95f
        prob[6 * detW + 5] = 0.95f
        prob[6 * detW + 6] = 0.95f

        val regions = PpOcrPostProcessor.extractBoxesFromDbMap(
            probMap = prob,
            detWidth = detW,
            detHeight = detH,
            origWidth = 256,
            origHeight = 256
        )
        assertEquals(1, regions.size)
        val r = regions.first()
        // Expanded beyond raw [40..120, 60..80] in 256x256 space
        assertTrue(r.left < 40 && r.right > 120)
        assertTrue(r.top < 60 && r.bottom > 80)
        assertTrue(r.score >= 0.89f)
    }

    @Test
    fun `CTC greedy decoder collapses duplicates, skips blanks, and decodes trailing space class`() {
        val dict = listOf("机", "械", "退", "款")
        val numClasses = dict.size + 2 // 0=blank, 1..4=chars, 5=' '
        // Sequence: [blank, 1(机), 1(机), 2(械), 0(blank), 5(' '), 3(退), 4(款)]
        val steps = intArrayOf(0, 1, 1, 2, 0, 5, 3, 4)
        val flat = FloatArray(steps.size * numClasses)
        steps.forEachIndexed { t, cls ->
            flat[t * numClasses + cls] = 0.96f
        }
        val decoded = PpOcrPostProcessor.decodeCtcGreedy(flat, steps.size, numClasses, dict)
        assertEquals("机械 退款", decoded.text)
        assertEquals(0.96f, decoded.confidence, 1e-4f)
    }

    @Test
    fun `bundled PP-OCRv4 assets and compact no-space PaddleOCR output parse end-to-end into exact WeChat refund`() {
        val modelDir = listOf(File("../app/src/main/assets/ppocr"), File("app/src/main/assets/ppocr"))
            .firstOrNull { it.isDirectory }
        assertNotNull(modelDir, "PP-OCRv4 assets directory must exist under app/src/main/assets/ppocr")
        val detFile = File(modelDir!!, "ch_PP-OCRv4_det_infer.onnx")
        val recFile = File(modelDir, "ch_PP-OCRv4_rec_infer.onnx")
        val keysFile = File(modelDir, "ppocr_keys_v1.txt")
        assertTrue(detFile.exists() && detFile.length() > 4_000_000L)
        assertTrue(recFile.exists() && recFile.length() > 10_000_000L)
        assertTrue(keysFile.exists())

        val dict = PpOcrPostProcessor.parseCharacterDictionary(keysFile.readText(Charsets.UTF_8))
        assertEquals(6623, dict.size)
        assertTrue("机" in dict && "械" in dict && "奕" in dict && "塘" in dict && "¥" in dict)

        // Exact line boxes produced by real PP-OCRv4 inference on WeChat RemittanceDetailUI
        // (note compact no-space timestamps "2026年11月28日15:52:26" and "已退款到零钱详情")
        val boxes = listOf(
            OcrTextBox("机械张奕塘已退还", 307, 327, 684, 384),
            OcrTextBox("¥0.01", 364, 442, 653, 549),
            OcrTextBox("已退款到零钱详情", 340, 586, 660, 633),
            OcrTextBox("转账时间", 94, 1522, 252, 1576),
            OcrTextBox("2026年11月28日15:52:14", 519, 1525, 957, 1573),
            OcrTextBox("退款时间", 94, 1601, 252, 1655),
            OcrTextBox("2026年11月28日15:52:26", 519, 1606, 956, 1648)
        )
        val sortedLines = OcrReadingOrderSorter.sortToPositionedLines(boxes, 2000).map { it.text }

        val zone = ZoneId.of("Asia/Shanghai")
        val capturedMillis = LocalDateTime.of(2026, 11, 28, 15, 52, 57).atZone(zone).toInstant().toEpochMilli()
        val expectedRefundMillis = LocalDateTime.of(2026, 11, 28, 15, 52, 26).atZone(zone).toInstant().toEpochMilli()
        val parsed = CaptureEngine().parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
                screenTexts = sortedLines,
                timestampMillis = capturedMillis
            ),
            captureSource = CaptureSource.OCR
        )
        assertNotNull(parsed, "PP-OCRv4 compact lines must parse end-to-end! lines=$sortedLines")
        assertEquals(TransactionType.REFUND, parsed!!.type)
        assertEquals(1L, parsed.amountCents)
        assertEquals("机械张奕塘", parsed.merchant)
        assertEquals(expectedRefundMillis, parsed.occurredAtMillis)
    }
}
