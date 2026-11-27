package com.moneyremember.engine

import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.RawNotificationEvent
import com.moneyremember.engine.model.TransactionType
import com.moneyremember.engine.parser.AlipayNotificationParser
import com.moneyremember.engine.parser.WeChatNotificationParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class NotificationParserTest {

    private val engine = CaptureEngine()
    private val now = 1_764_216_000_000L

    @Test
    fun `wechat receipt notification parses as income`() {
        val tx = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付收款128.50元(朋友到店)",
                timestampMillis = now
            )
        )
        assertNotNull(tx)
        assertEquals(12850L, tx!!.amountCents)
        assertEquals(TransactionType.INCOME, tx.type)
        assertEquals(PaymentPlatform.WECHAT, tx.platform)
        assertEquals(CaptureSource.NOTIFICATION, tx.captureSource)
        assertEquals("收款转账", tx.category)
    }

    @Test
    fun `wechat bundled multi-line and short receipt notifications parse as income`() {
        val bundled = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信",
                content = "2条新消息\n[2条]微信支付: 微信支付收款12.80元",
                timestampMillis = now
            )
        )
        assertNotNull(bundled)
        assertEquals(1280L, bundled!!.amountCents)
        assertEquals(TransactionType.INCOME, bundled.type)

        val shortReceipt = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "收款0.01元",
                timestampMillis = now
            )
        )
        assertNotNull(shortReceipt)
        assertEquals(1L, shortReceipt!!.amountCents)
        assertEquals(TransactionType.INCOME, shortReceipt.type)

        val assistant = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信收款助手",
                content = "收款到账50.00元，付款方：张三",
                timestampMillis = now
            )
        )
        assertNotNull(assistant)
        assertEquals(5000L, assistant!!.amountCents)
        assertEquals(TransactionType.INCOME, assistant.type)
        assertEquals("张三", assistant.merchant)

        // Recipient accepting YOUR transfer in notification must be EXPENSE, NEVER INCOME!
        val friendAcceptedNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "孙奇远已收钱50.00元",
                timestampMillis = now
            )
        )
        assertNotNull(friendAcceptedNotif)
        assertEquals(5000L, friendAcceptedNotif!!.amountCents)
        assertEquals(TransactionType.EXPENSE, friendAcceptedNotif.type)
    }

    @Test
    fun `wechat auto debit and voucher notification parses merchant and category`() {
        val tx = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付凭证：向瑞幸咖啡付款￥18.50，使用零钱支付",
                timestampMillis = now
            )
        )
        assertNotNull(tx)
        assertEquals(1850L, tx!!.amountCents)
        assertEquals(TransactionType.EXPENSE, tx.type)
        assertEquals("瑞幸咖啡", tx.merchant)
        assertEquals("微信零钱", tx.accountHint)
        assertEquals("餐饮美食", tx.category)
    }

    @Test
    fun `wechat transit code and refund and transfer notifications`() {
        val transit = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "深圳地铁乘车码扣费3.00元",
                timestampMillis = now
            )
        )
        assertNotNull(transit)
        assertEquals(300L, transit!!.amountCents)
        assertEquals(TransactionType.EXPENSE, transit.type)
        assertEquals("交通出行", transit.category)

        val refund = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付退款通知：已退回零钱￥29.90",
                timestampMillis = now
            )
        )
        assertNotNull(refund)
        assertEquals(2990L, refund!!.amountCents)
        assertEquals(TransactionType.REFUND, refund.type)
        assertEquals("退款返现", refund.category)

        val withdraw = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "零钱提现已到账500.00元至招商银行(1234)",
                timestampMillis = now
            )
        )
        assertNotNull(withdraw)
        assertEquals(50000L, withdraw!!.amountCents)
        assertEquals(TransactionType.TRANSFER, withdraw.type)
        assertEquals("1234", withdraw.cardTail)
    }

    @Test
    fun `wechat non-payment chat and unconfirmed transfer are ignored`() {
        val chat = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "小明",
                content = "今天午饭花了35元",
                timestampMillis = now
            )
        )
        assertNull(chat)

        val unconfirmedTransfer = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "小明",
                content = "[转账]请你确认收钱 200.00元",
                timestampMillis = now
            )
        )
        assertNull(unconfirmedTransfer)

        val failedPay = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "支付失败：余额不足，未能扣除￥99.00",
                timestampMillis = now
            )
        )
        assertNull(failedPay)
    }

    @Test
    fun `alipay expense income yuebao and transfer notifications`() {
        val expense = engine.parseNotification(
            RawNotificationEvent(
                packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
                title = "支付宝交易提醒",
                content = "你已成功向星巴克付款36.00元，使用花呗",
                timestampMillis = now
            )
        )
        assertNotNull(expense)
        assertEquals(3600L, expense!!.amountCents)
        assertEquals(TransactionType.EXPENSE, expense.type)
        assertEquals("星巴克", expense.merchant)
        assertEquals("支付宝花呗", expense.accountHint)
        assertEquals("餐饮美食", expense.category)

        val income = engine.parseNotification(
            RawNotificationEvent(
                packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
                title = "支付宝通知",
                content = "支付宝到账88.88元",
                timestampMillis = now
            )
        )
        assertNotNull(income)
        assertEquals(8888L, income!!.amountCents)
        assertEquals(TransactionType.INCOME, income.type)

        val yuebao = engine.parseNotification(
            RawNotificationEvent(
                packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
                title = "余额宝",
                content = "余额宝昨日收益0.63元已到账",
                timestampMillis = now
            )
        )
        assertNotNull(yuebao)
        assertEquals(63L, yuebao!!.amountCents)
        assertEquals(TransactionType.INCOME, yuebao.type)
        assertEquals("理财收益", yuebao.category)

        val huabeiRepay = engine.parseNotification(
            RawNotificationEvent(
                packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
                title = "花呗",
                content = "花呗还款成功1,250.00元",
                timestampMillis = now
            )
        )
        assertNotNull(huabeiRepay)
        assertEquals(125000L, huabeiRepay!!.amountCents)
        assertEquals(TransactionType.TRANSFER, huabeiRepay.type)
        assertEquals("信用还款", huabeiRepay.category)
    }

    @Test
    fun `alipay marketing and bill-ready notices are ignored`() {
        val billNotice = engine.parseNotification(
            RawNotificationEvent(
                packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
                title = "花呗",
                content = "您11月花呗账单已出，账单金额2345.00元",
                timestampMillis = now
            )
        )
        assertNull(billNotice)

        val forest = engine.parseNotification(
            RawNotificationEvent(
                packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
                title = "蚂蚁森林",
                content = "好友偷取了你的能量，领红包最高可得88元",
                timestampMillis = now
            )
        )
        assertNull(forest)
    }

    @Test
    fun `sms app notification fallback captures bank sms without sms permission`() {
        val tx = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.xiaomi.mms",
                title = "95555",
                content = "【招商银行】您尾号1234的储蓄卡11月27日12:05财付通消费人民币38.50元，余额12,345.67元。",
                timestampMillis = now
            )
        )
        assertNotNull(tx)
        assertEquals(3850L, tx!!.amountCents)
        assertEquals(TransactionType.EXPENSE, tx.type)
        assertEquals(PaymentPlatform.WECHAT, tx.platform)
        assertEquals("1234", tx.cardTail)
        assertEquals(1234567L, tx.balanceAfterCents)
    }
}
