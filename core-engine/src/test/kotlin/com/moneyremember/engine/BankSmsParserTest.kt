package com.moneyremember.engine

import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.RawSmsEvent
import com.moneyremember.engine.model.TransactionType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class BankSmsParserTest {

    private val engine = CaptureEngine()
    private val now = 1_764_216_000_000L

    @Test
    fun `parses cmb wechat linked card expense and remaining balance`() {
        val tx = engine.parseBankSms(
            RawSmsEvent(
                sender = "95555",
                body = "【招商银行】您账户1234于11月27日12:05通过财付通快捷支付人民币42.80元，当前余额5,600.20元。",
                timestampMillis = now
            )
        )
        assertNotNull(tx)
        assertEquals(4280L, tx!!.amountCents)
        assertEquals(TransactionType.EXPENSE, tx.type)
        assertEquals(PaymentPlatform.WECHAT, tx.platform)
        assertEquals(CaptureSource.BANK_SMS, tx.captureSource)
        assertEquals("1234", tx.cardTail)
        assertEquals(560020L, tx.balanceAfterCents)
        assertEquals("微信支付(财付通)", tx.merchant)
    }

    @Test
    fun `parses icbc alipay expense and salary income`() {
        val expense = engine.parseBankSms(
            RawSmsEvent(
                sender = "95588",
                body = "您尾号8899卡11月27日08:30快捷支付(支付宝)支出15.00元，余额800.00元。【工商银行】",
                timestampMillis = now
            )
        )
        assertNotNull(expense)
        assertEquals(1500L, expense!!.amountCents)
        assertEquals(TransactionType.EXPENSE, expense.type)
        assertEquals(PaymentPlatform.ALIPAY, expense.platform)
        assertEquals("8899", expense.cardTail)

        val salary = engine.parseBankSms(
            RawSmsEvent(
                sender = "95588",
                body = "【中国工商银行】您尾号8899储蓄卡11月25日10:00代发工资收入人民币15,800.00元，可用余额26,300.00元。",
                timestampMillis = now
            )
        )
        assertNotNull(salary)
        assertEquals(1580000L, salary!!.amountCents)
        assertEquals(TransactionType.INCOME, salary.type)
        assertEquals("工资薪金", salary.category)
        assertEquals(2630000L, salary.balanceAfterCents)
    }

    @Test
    fun `parses credit card refund properly`() {
        val refund = engine.parseBankSms(
            RawSmsEvent(
                sender = "95533",
                body = "【建设银行】您尾号6677信用卡收到支付宝退款人民币199.00元。",
                timestampMillis = now
            )
        )
        assertNotNull(refund)
        assertEquals(19900L, refund!!.amountCents)
        assertEquals(TransactionType.REFUND, refund.type)
        assertEquals(PaymentPlatform.ALIPAY, refund.platform)
        assertEquals("退款返现", refund.category)
    }

    @Test
    fun `rejects otp codes statement notices and failed charges`() {
        val otp = engine.parseBankSms(
            RawSmsEvent(
                sender = "95555",
                body = "【招商银行】验证码382910，您正在支付120.00元，请勿泄露。",
                timestampMillis = now
            )
        )
        assertNull(otp)

        val statement = engine.parseBankSms(
            RawSmsEvent(
                sender = "95555",
                body = "【招商银行】您11月本期账单金额4,500.00元，最低还款450.00元，最后还款日12月15日。",
                timestampMillis = now
            )
        )
        assertNull(statement)

        val failed = engine.parseBankSms(
            RawSmsEvent(
                sender = "95588",
                body = "【工商银行】您尾号8899卡消费99.00元失败，原因：余额不足。",
                timestampMillis = now
            )
        )
        assertNull(failed)
    }
}
