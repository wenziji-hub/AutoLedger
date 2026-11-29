package com.moneyremember.engine

import com.moneyremember.engine.dedup.HistoricalReentryPolicy
import com.moneyremember.engine.dedup.HistoricalReentryVerdict
import com.moneyremember.engine.ledger.BalanceFreshness
import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.RawAccessibilityEvent
import com.moneyremember.engine.model.TransactionType
import com.moneyremember.engine.parser.AccessibilityScreenParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDateTime
import java.time.ZoneId

/** Field report on v1.7.2: transfer refunds opened 25 h / 41 h later were logged PARSE_SKIPPED instead of recorded. */
class HistoricalReentryTest {

    private fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int, s: Int): Long =
        LocalDateTime.of(y, mo, d, h, mi, s).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun ocrDetail(lines: List<String>, nowMillis: Long) = RawAccessibilityEvent(
        packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
        className = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
        screenTexts = lines,
        timestampMillis = nowMillis
    )

    /** Real OCR frame from 11-29 16:44:59, including the ghost text bleeding in from the layer behind. */
    private val noisyRefundFrame27 = listOf(
        "其", "其", "valuesin the", "机械张奕塘 已退还", "登C5UI", "¥0.01", "我发弹事", "已退款到零钱 详情", "理", "零看",
        "转账时间", "2026年11月27日23:20:18", "F天", "寄存器", "退款时间", "2026年11月27日23:21:06", "人正在", "退", "带你从", "的逻辑"
    )

    private val cleanRefundFrame28 = listOf(
        "机械张奕塘 已退还", "￥0.01", "已退款到零钱 详情", "转账时间", "2026年11月28日15:52:14", "退款时间", "2026年11月28日15:52:26"
    )

    @Test
    fun `old refund detail is rejected by the live parser but parses fully when history is allowed`() {
        val now27 = at(2026, 11, 29, 16, 44, 59)
        val event27 = ocrDetail(noisyRefundFrame27, now27)
        assertNull(AccessibilityScreenParser.parse(event27, CaptureSource.OCR))

        val tx27 = AccessibilityScreenParser.parse(event27, CaptureSource.OCR, allowHistoricalReentry = true)
        assertNotNull(tx27)
        assertEquals(TransactionType.REFUND, tx27!!.type)
        assertEquals(1L, tx27.amountCents)
        assertTrue(tx27.merchant.contains("机械张奕塘"), tx27.merchant)
        // The refund time, not the earlier transfer time, is when the money came back
        assertEquals(at(2026, 11, 27, 23, 21, 6), tx27.occurredAtMillis)

        val now28 = at(2026, 11, 29, 16, 43, 7)
        val tx28 = AccessibilityScreenParser.parse(ocrDetail(cleanRefundFrame28, now28), CaptureSource.OCR, allowHistoricalReentry = true)
        assertEquals(TransactionType.REFUND, tx28!!.type)
        assertEquals(1L, tx28.amountCents)
        assertEquals(at(2026, 11, 28, 15, 52, 26), tx28.occurredAtMillis)
    }

    @Test
    fun `missing bills up to 7 days old are back-filled, recorded or older ones are skipped with a reason`() {
        val now = at(2026, 11, 29, 16, 44, 59)
        val refund27 = at(2026, 11, 27, 23, 21, 6) // 41 h old: the old 12 h window dropped it

        assertEquals(
            HistoricalReentryVerdict.MISSING_BACKFILL,
            HistoricalReentryPolicy.decide(deletedByUser = false, occurredAtMillis = refund27, nowMillis = now) { false }
        )
        assertEquals(
            HistoricalReentryVerdict.ALREADY_RECORDED,
            HistoricalReentryPolicy.decide(deletedByUser = false, occurredAtMillis = refund27, nowMillis = now) { true }
        )

        var dbQueried = false
        val eightDaysAgo = now - 8 * 24 * 3_600_000L
        val tooOld = HistoricalReentryPolicy.decide(false, eightDaysAgo, now) { dbQueried = true; false }
        assertEquals(HistoricalReentryVerdict.OUT_OF_WINDOW, tooOld)
        assertFalse(tooOld.allowed)
        assertTrue(tooOld.skipReason.isNotBlank())
        assertFalse(dbQueried, "no DB query for pages outside the window")

        assertEquals(
            HistoricalReentryVerdict.FUTURE_TIMESTAMP,
            HistoricalReentryPolicy.decide(false, now + 5 * 60_000L, now) { false }
        )
        // A bill the user just deleted may always be recorded again, whatever its age
        assertEquals(
            HistoricalReentryVerdict.DELETED_REENTRY,
            HistoricalReentryPolicy.decide(deletedByUser = true, occurredAtMillis = eightDaysAgo, nowMillis = now) { true }
        )

        // Back-filled history never moves today's balance
        assertFalse(BalanceFreshness.isLiveCapture(CaptureSource.OCR, refund27, now))
    }
}
