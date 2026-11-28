package com.moneyremember.engine

import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.RawAccessibilityEvent
import com.moneyremember.engine.model.RawNotificationEvent
import com.moneyremember.engine.model.TransactionType
import com.moneyremember.engine.parser.AccessibilityScreenParser
import com.moneyremember.engine.parser.OcrReadingOrderSorter
import com.moneyremember.engine.parser.OcrValidationOutcome
import com.moneyremember.engine.parser.PositionedOcrLine
import com.moneyremember.engine.parser.WeChatNotificationParser
import com.moneyremember.engine.parser.WeChatOcrGuard
import com.moneyremember.engine.parser.WeChatPaymentDraftTracker
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WeChatOcrAntiMisreadTest {

    @Test
    fun `bottom promo ads on payment success screen are stripped before parsing`() {
        val positioned = listOf(
            PositionedOcrLine("支付成功", 0.14f),
            PositionedOcrLine("瑞幸咖啡", 0.24f),
            PositionedOcrLine("￥18.50", 0.34f),
            PositionedOcrLine("支付方式", 0.44f),
            PositionedOcrLine("零钱", 0.44f),
            // Bottom-half ads that often corrupt OCR merchant/amount:
            PositionedOcrLine("支付有礼", 0.68f),
            PositionedOcrLine("立减金￥5.00", 0.74f),
            PositionedOcrLine("满30减5", 0.78f),
            PositionedOcrLine("完成", 0.88f)
        )

        val filtered = OcrReadingOrderSorter.filterTopPaymentZone(
            lines = positioned,
            activityClass = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity"
        )
        assertFalse(filtered.any { it.contains("支付有礼") || it.contains("立减金") || it.contains("满30减5") })
        assertTrue(filtered.contains("瑞幸咖啡"))
        assertTrue(filtered.contains("￥18.50"))

        val parsed = AccessibilityScreenParser.parse(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = filtered,
                timestampMillis = 1_700_000_000_000L
            ),
            captureSource = CaptureSource.OCR
        )
        assertNotNull(parsed)
        assertEquals(1850L, parsed!!.amountCents)
        assertEquals("瑞幸咖啡", parsed.merchant)
    }

    @Test
    fun `bottom half password sheet blockers are preserved and never parsed`() {
        val positioned = listOf(
            PositionedOcrLine("瑞幸咖啡", 0.48f),
            PositionedOcrLine("￥18.50", 0.54f),
            PositionedOcrLine("请输入支付密码", 0.68f),
            PositionedOcrLine("零钱", 0.75f)
        )
        val filtered = OcrReadingOrderSorter.filterTopPaymentZone(
            lines = positioned,
            activityClass = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity"
        )
        assertTrue(filtered.contains("请输入支付密码"))
        val parsed = AccessibilityScreenParser.parse(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = filtered,
                timestampMillis = 1_700_000_000_000L
            ),
            captureSource = CaptureSource.OCR
        )
        assertNull(parsed)
    }

    @Test
    fun `native RemittanceUI and RemittanceBusiUI drafts override OCR prefix-digit corruption`() {
        val now = 1_700_000_000_000L
        val draftTracker = WeChatPaymentDraftTracker()
        val guard = WeChatOcrGuard()

        // 1. User typed exact ¥12.50 on native merchant QR screen (`RemittanceBusiUI`)
        draftTracker.observeScreen(
            activityClass = "com.tencent.mm.plugin.remittance.ui.RemittanceBusiUI",
            rawTexts = listOf("付款给美宜佳便利店", "付款金额", "￥", "12.50", "付款"),
            activeChatPeer = "",
            timestampMillis = now
        )
        assertNotNull(draftTracker.peekActiveMerchantQrDraft(now + 1_000L))

        // 2. Kinda OCR misreads bold "￥12.50" as "412.50" (leading "4" artifact from "￥")!
        val ocrLines = listOf("支付成功", "美宜佳便利店", "412.50", "完成")
        val rawParsed = AccessibilityScreenParser.parse(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = ocrLines,
                timestampMillis = now + 2_000L
            ),
            captureSource = CaptureSource.OCR
        )
        assertNotNull(rawParsed)
        assertEquals(41_250L, rawParsed!!.amountCents)

        val outcome = guard.validate(
            activityClass = "UIPageFragmentActivity",
            parsed = rawParsed,
            ocrLines = ocrLines,
            draftTracker = draftTracker,
            activeChatPeer = "",
            timestampMillis = now + 2_000L
        )
        assertTrue(outcome is OcrValidationOutcome.Accepted)
        val accepted = outcome as OcrValidationOutcome.Accepted
        // Ground-truth native draft automatically corrected 412.50 -> exact 12.50!
        assertEquals(1_250L, accepted.transaction.amountCents)
    }

    @Test
    fun `two-frame consensus blocks single-frame large OCR misread and accepts consistent second frame`() {
        val now = 1_700_000_000_000L
        val draftTracker = WeChatPaymentDraftTracker()
        val guard = WeChatOcrGuard()

        // Frame 1: OCR misreads ¥18.50 as "418.50" (no currency prefix, >= 100 yuan) -> held!
        val badLines = listOf("支付成功", "星巴克", "418.50", "完成")
        val badParsed = AccessibilityScreenParser.parse(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "UIPageFragmentActivity",
                screenTexts = badLines,
                timestampMillis = now
            ),
            captureSource = CaptureSource.OCR
        )!!
        val out1 = guard.validate("UIPageFragmentActivity", badParsed, badLines, draftTracker, "", now)
        assertTrue(out1 is OcrValidationOutcome.PendingSecondFrame)

        // Frame 2: Clean read ¥18.50 with currency symbol (< 100 yuan) -> accepted immediately with exact 18.50!
        val goodLines = listOf("支付成功", "星巴克", "¥18,50", "完成")
        val goodParsed = AccessibilityScreenParser.parse(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "UIPageFragmentActivity",
                screenTexts = goodLines,
                timestampMillis = now + 700L
            ),
            captureSource = CaptureSource.OCR
        )!!
        assertEquals(1850L, goodParsed.amountCents)
        val out2 = guard.validate("UIPageFragmentActivity", goodParsed, goodLines, draftTracker, "", now + 700L)
        assertTrue(out2 is OcrValidationOutcome.Accepted)
        assertEquals(1850L, (out2 as OcrValidationOutcome.Accepted).transaction.amountCents)

        // Real large payment (>= ¥100.00) with 2 consistent frames -> accepted on frame 2!
        val bigLines = listOf("支付成功", "山姆会员商店", "￥256.00", "完成")
        val bigParsed = AccessibilityScreenParser.parse(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "UIPageFragmentActivity",
                screenTexts = bigLines,
                timestampMillis = now + 10_000L
            ),
            captureSource = CaptureSource.OCR
        )!!
        assertTrue(guard.validate("UIPageFragmentActivity", bigParsed, bigLines, draftTracker, "", now + 10_000L) is OcrValidationOutcome.PendingSecondFrame)
        val bigOut2 = guard.validate("UIPageFragmentActivity", bigParsed, bigLines, draftTracker, "", now + 10_800L)
        assertTrue(bigOut2 is OcrValidationOutcome.Accepted)
        assertEquals(25_600L, (bigOut2 as OcrValidationOutcome.Accepted).transaction.amountCents)
    }

    @Test
    fun `accessibility screen reader TYPE_ANNOUNCEMENT is parsed cleanly`() {
        val parsed = WeChatNotificationParser.parse(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "无障碍播报",
                content = "支付成功，已支付18.50元，支付方式零钱",
                timestampMillis = 1_700_000_000_000L
            )
        )
        assertNotNull(parsed)
        assertEquals(1850L, parsed!!.amountCents)
        assertEquals(TransactionType.EXPENSE, parsed.type)
        assertEquals("微信零钱", parsed.accountHint)
    }
}
