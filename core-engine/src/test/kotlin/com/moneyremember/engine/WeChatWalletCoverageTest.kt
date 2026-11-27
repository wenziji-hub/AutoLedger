package com.moneyremember.engine

import com.moneyremember.engine.model.RawAccessibilityEvent
import com.moneyremember.engine.model.TransactionType
import com.moneyremember.engine.parser.AccessibilityScreenParser
import com.moneyremember.engine.parser.WeChatPayServiceCard
import com.moneyremember.engine.parser.WeChatPayServiceCardTracker
import com.moneyremember.engine.parser.WeChatPayServiceSnapshot
import com.moneyremember.engine.parser.WeChatWalletDetailParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDateTime
import java.time.ZoneId

class WeChatWalletCoverageTest {

    private val zone = ZoneId.of("Asia/Shanghai")
    private val nowMillis = LocalDateTime.of(2026, 11, 27, 18, 55, 0)
        .atZone(zone)
        .toInstant()
        .toEpochMilli()

    @Test
    fun `wechat pay service card parses QR expense and QR receipt accurately without re-emitting old cards`() {
        val tracker = WeChatPayServiceCardTracker(zoneId = zone)

        val oldYesterdayCard = WeChatPayServiceCard(
            cardTitle = "微信支付凭证",
            tokens = listOf("微信支付凭证", "付款金额", "￥99.00", "收款方", "昨天超市", "付款方式", "零钱"),
            timeDividerAbove = "昨天 18:00"
        )
        val freshQrExpense = WeChatPayServiceCard(
            cardTitle = "微信支付凭证",
            tokens = listOf("微信支付凭证", "付款金额", "￥", "18.50", "收款方", "瑞幸咖啡", "付款方式", "零钱", "查看账单详情"),
            timeDividerAbove = "下午6:50"
        )
        val freshQrIncome = WeChatPayServiceCard(
            cardTitle = "收款到账通知",
            tokens = listOf("收款到账通知", "收款金额", "￥0.01", "付款方", "孙奇远", "汇总", "今日第2笔收款，共计￥10.01"),
            timeDividerAbove = "下午6:52"
        )

        val firstEmit = tracker.evaluate(
            WeChatPayServiceSnapshot(
                serviceName = "微信支付",
                cards = listOf(oldYesterdayCard, freshQrExpense, freshQrIncome),
                timestampMillis = nowMillis,
                justScrolled = false
            )
        )

        // Only the 2 fresh cards should emit (yesterday ignored, and QR income grabs ￥0.01 NOT summary ￥10.01!)
        assertEquals(2, firstEmit.size)
        assertEquals(1850L, firstEmit[0].amountCents)
        assertEquals(TransactionType.EXPENSE, firstEmit[0].type)
        assertEquals("瑞幸咖啡", firstEmit[0].merchant)
        assertEquals("零钱", firstEmit[0].accountHint)

        assertEquals(1L, firstEmit[1].amountCents)
        assertEquals(TransactionType.INCOME, firstEmit[1].type)
        assertEquals("孙奇远", firstEmit[1].merchant)
        assertEquals("微信零钱", firstEmit[1].accountHint)

        // Second scan of the same screen must emit NOTHING!
        val repeatEmit = tracker.evaluate(
            WeChatPayServiceSnapshot(
                serviceName = "微信支付",
                cards = listOf(oldYesterdayCard, freshQrExpense, freshQrIncome),
                timestampMillis = nowMillis + 3_000L,
                justScrolled = false
            )
        )
        assertTrue(repeatEmit.isEmpty())
    }

    @Test
    fun `wechat pay service card skips old morning card from same day when over 20 minutes old`() {
        val tracker = WeChatPayServiceCardTracker(zoneId = zone)
        val morningCard = WeChatPayServiceCard(
            cardTitle = "微信支付凭证",
            tokens = listOf("微信支付凭证", "付款金额", "￥12.00", "收款方", "早餐店", "付款方式", "零钱"),
            timeDividerAbove = "上午8:30"
        )
        val emitted = tracker.evaluate(
            WeChatPayServiceSnapshot(
                serviceName = "微信支付",
                cards = listOf(morningCard),
                timestampMillis = nowMillis,
                justScrolled = false
            )
        )
        assertTrue(emitted.isEmpty(), "Cards older than 20 minutes should not trigger on passive chat entry")
    }

    @Test
    fun `wechat wallet detail page parses all income expense rows and exact latest balance`() {
        val event = RawAccessibilityEvent(
            packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
            className = "com.tencent.mm.plugin.wallet.balance.ui.WalletBalanceDetailUI",
            screenTexts = listOf(
                "零钱明细",
                "二维码收款-来自孙奇远",
                "+0.01",
                "2026-11-27 18:50:12",
                "余额 128.57",
                "扫二维码付款-给便利店",
                "-12.50",
                "2026-11-27 18:45:03",
                "余额 128.56",
                "转账-转给孙奇远",
                "-0.01",
                "11月27日 18:14",
                "余额",
                "141.06",
                "微信红包-发给群聊",
                "-5.00",
                "今天 17:20",
                "余额 141.07",
                "零钱提现",
                "-50.00",
                "2026-11-27 16:00:00",
                "余额 146.07"
            ),
            timestampMillis = nowMillis
        )

        val batch = WeChatWalletDetailParser.parse(event, zoneId = zone)
        assertNotNull(batch)
        assertEquals("微信零钱", batch!!.accountName)
        assertEquals(12857L, batch.latestBalanceCents)
        assertEquals(5, batch.transactions.size)

        // Row 1: QR receive
        assertEquals(1L, batch.transactions[0].amountCents)
        assertEquals(TransactionType.INCOME, batch.transactions[0].type)
        assertEquals("孙奇远", batch.transactions[0].merchant)
        assertEquals(12857L, batch.transactions[0].balanceAfterCents)

        // Row 2: QR pay
        assertEquals(1250L, batch.transactions[1].amountCents)
        assertEquals(TransactionType.EXPENSE, batch.transactions[1].type)
        assertEquals("便利店", batch.transactions[1].merchant)
        assertEquals(12856L, batch.transactions[1].balanceAfterCents)

        // Row 3: Friend transfer out
        assertEquals(1L, batch.transactions[2].amountCents)
        assertEquals(TransactionType.EXPENSE, batch.transactions[2].type)
        assertEquals("孙奇远", batch.transactions[2].merchant)
        assertEquals(14106L, batch.transactions[2].balanceAfterCents)

        // Row 4: Red packet sent
        assertEquals(500L, batch.transactions[3].amountCents)
        assertEquals(TransactionType.EXPENSE, batch.transactions[3].type)
        assertEquals("群聊", batch.transactions[3].merchant)

        // Row 5: Withdraw -> TRANSFER
        assertEquals(5000L, batch.transactions[4].amountCents)
        assertEquals(TransactionType.TRANSFER, batch.transactions[4].type)
    }
}
