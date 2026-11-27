package com.moneyremember.engine

import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.RawAccessibilityEvent
import com.moneyremember.engine.model.TransactionType
import com.moneyremember.engine.parser.AccessibilityScreenParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class AccessibilityScreenParserTest {

    private val engine = CaptureEngine()
    private val now = 1_764_216_000_000L

    @Test
    fun `wechat pay success screen with split currency symbol parses accurately`() {
        val tx = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                screenTexts = listOf(
                    "支付成功",
                    "瑞幸咖啡(软件园店)",
                    "￥",
                    "18.50",
                    "支付方式",
                    "招商银行储蓄卡(1234)",
                    "完成"
                ),
                timestampMillis = now
            )
        )
        assertNotNull(tx)
        assertEquals(1850L, tx!!.amountCents)
        assertEquals(TransactionType.EXPENSE, tx.type)
        assertEquals(PaymentPlatform.WECHAT, tx.platform)
        assertEquals(CaptureSource.ACCESSIBILITY, tx.captureSource)
        assertEquals("瑞幸咖啡(软件园店)", tx.merchant)
        assertEquals("招商银行储蓄卡(1234)", tx.accountHint)
        assertEquals("1234", tx.cardTail)
        assertEquals("餐饮美食", tx.category)
    }

    @Test
    fun `wechat bill detail screen extracts trade number`() {
        val tx = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                screenTexts = listOf(
                    "账单详情",
                    "美团外卖",
                    "-36.80",
                    "当前状态",
                    "支付成功",
                    "支付方式",
                    "零钱",
                    "交易单号",
                    "4200002418202611271234567890"
                ),
                timestampMillis = now
            )
        )
        assertNotNull(tx)
        assertEquals(3680L, tx!!.amountCents)
        assertEquals(TransactionType.EXPENSE, tx.type)
        assertEquals("美团外卖", tx.merchant)
        assertEquals("零钱", tx.accountHint)
        assertEquals("4200002418202611271234567890", tx.tradeNo)
        assertEquals("餐饮美食", tx.category)
    }

    @Test
    fun `wechat red packet opened parses as income`() {
        val tx = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                screenTexts = listOf(
                    "老王的红包",
                    "66.66",
                    "元",
                    "已存入零钱，可直接消费"
                ),
                timestampMillis = now
            )
        )
        assertNotNull(tx)
        assertEquals(6666L, tx!!.amountCents)
        assertEquals(TransactionType.INCOME, tx.type)
        assertEquals("老王的红包", tx.merchant)
        assertEquals("收款转账", tx.category)
    }

    @Test
    fun `wechat transfer accepted and qr receipt notice screens parse as income`() {
        val transferIn = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                screenTexts = listOf(
                    "你已收款，资金已存入零钱",
                    "￥",
                    "100.00",
                    "立即查看",
                    "转账时间",
                    "2026年11月27日 14:00:00"
                ),
                timestampMillis = now
            )
        )
        assertNotNull(transferIn)
        assertEquals(10000L, transferIn!!.amountCents)
        assertEquals(TransactionType.INCOME, transferIn.type)
        assertEquals("微信零钱", transferIn.accountHint)

        val qrNoticeCard = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                screenTexts = listOf(
                    "微信支付",
                    "收款到账通知",
                    "收款金额",
                    "￥50.00",
                    "汇总",
                    "今日第2笔收款，共计￥88.00",
                    "付款方",
                    "李四"
                ),
                timestampMillis = now
            )
        )
        assertNotNull(qrNoticeCard)
        assertEquals(5000L, qrNoticeCard!!.amountCents)
        assertEquals(TransactionType.INCOME, qrNoticeCard.type)
        assertEquals("李四", qrNoticeCard.merchant)

        val qrLivePage = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                screenTexts = listOf(
                    "二维码收款",
                    "扫一扫向我付钱",
                    "设置金额",
                    "保存收款码",
                    "张三",
                    "￥10.00",
                    "已收款"
                ),
                timestampMillis = now
            )
        )
        assertNotNull(qrLivePage)
        assertEquals(1000L, qrLivePage!!.amountCents)
        assertEquals(TransactionType.INCOME, qrLivePage.type)
        assertEquals("张三", qrLivePage.merchant)

        // Recipient accepted YOUR outgoing transfer => EXPENSE (not income!)
        val sentAccepted = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                screenTexts = listOf(
                    "对方已收款",
                    "￥200.00",
                    "转账时间",
                    "2026年11月27日 14:05:00"
                ),
                timestampMillis = now
            )
        )
        assertNotNull(sentAccepted)
        assertEquals(20000L, sentAccepted!!.amountCents)
        assertEquals(TransactionType.EXPENSE, sentAccepted.type)

        // Transfer accepted screen that also contains a "查看我的零钱" link must NOT be blocked as wallet overview!
        val transferWithWalletLink = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
                screenTexts = listOf(
                    "已收钱",
                    "￥\u00A012.34",
                    "已存入零钱",
                    "查看我的零钱",
                    "转账时间",
                    "2026年11月27日 17:00:00",
                    "收款时间",
                    "2026年11月27日 17:00:08"
                ),
                timestampMillis = now
            )
        )
        assertNotNull(transferWithWalletLink)
        assertEquals(1234L, transferWithWalletLink!!.amountCents)
        assertEquals(TransactionType.INCOME, transferWithWalletLink.type)

        // Offline OCR frequently reads bold "¥0.01" as "Y0.01" or "羊0.01"
        val ocrTransfer = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
                screenTexts = listOf(
                    "已收钱",
                    "Y0.01",
                    "已存入零钱，可直接消费",
                    "转账时间",
                    "2026年11月27日 17:34:00",
                    "收款时间",
                    "2026年11月27日 17:34:05"
                ),
                timestampMillis = now
            )
        )
        assertNotNull(ocrTransfer)
        assertEquals(1L, ocrTransfer!!.amountCents)
        assertEquals(TransactionType.INCOME, ocrTransfer.type)

        // CRITICAL REGRESSION: When a friend (e.g. "孙奇远") accepts YOUR outgoing transfer,
        // WeChat shows "孙奇远已收钱" / "已被接收" — MUST be EXPENSE (NEVER INCOME!) and merchant = "孙奇远"!
        val namedFriendAccepted = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
                screenTexts = listOf(
                    "孙奇远已收钱",
                    "￥50.00",
                    "转账时间",
                    "2026年11月27日 17:40:00",
                    "收钱时间",
                    "2026年11月27日 17:41:00"
                ),
                timestampMillis = now
            )
        )
        assertNotNull(namedFriendAccepted)
        assertEquals(5000L, namedFriendAccepted!!.amountCents)
        assertEquals(TransactionType.EXPENSE, namedFriendAccepted.type)
        assertEquals("孙奇远", namedFriendAccepted.merchant)

        val friendAcceptedReceived = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                screenTexts = listOf(
                    "孙奇远",
                    "已被接收",
                    "￥10.00"
                ),
                timestampMillis = now
            )
        )
        assertNotNull(friendAcceptedReceived)
        assertEquals(1000L, friendAcceptedReceived!!.amountCents)
        assertEquals(TransactionType.EXPENSE, friendAcceptedReceived.type)
    }

    @Test
    fun `alipay pay success ignores coupon discount and extracts actual amount`() {
        val tx = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_ALIPAY,
                screenTexts = listOf(
                    "支付成功",
                    "滴滴出行",
                    "已优惠￥3.00",
                    "实付",
                    "￥24.60",
                    "付款方式",
                    "花呗",
                    "完成"
                ),
                timestampMillis = now
            )
        )
        assertNotNull(tx)
        assertEquals(2460L, tx!!.amountCents)
        assertEquals(TransactionType.EXPENSE, tx.type)
        assertEquals(PaymentPlatform.ALIPAY, tx.platform)
        assertEquals("滴滴出行", tx.merchant)
        assertEquals("花呗", tx.accountHint)
        assertEquals("交通出行", tx.category)
    }

    @Test
    fun `rejects pre-payment password confirmation and wallet balance screens`() {
        val prePay = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                screenTexts = listOf("确认支付", "请输入支付密码", "瑞幸咖啡", "￥18.50", "零钱"),
                timestampMillis = now
            )
        )
        assertNull(prePay)

        val wallet = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                screenTexts = listOf("我的零钱", "￥1,288.00", "充值", "提现"),
                timestampMillis = now
            )
        )
        assertNull(wallet)

        val alipayAssets = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_ALIPAY,
                screenTexts = listOf("总资产", "￥52,300.00", "余额宝总金额", "花呗"),
                timestampMillis = now
            )
        )
        assertNull(alipayAssets)
    }
}
