package com.moneyremember.engine

import com.moneyremember.engine.dedup.TransactionDeduplicator
import com.moneyremember.engine.ledger.BalanceEffects
import com.moneyremember.engine.ledger.BalanceFreshness
import com.moneyremember.engine.ledger.TransferLegs
import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.DeduplicationDecision
import com.moneyremember.engine.model.ExistingRecordSnapshot
import com.moneyremember.engine.model.RawAccessibilityEvent
import com.moneyremember.engine.model.RawNotificationEvent
import com.moneyremember.engine.model.RawSmsEvent
import com.moneyremember.engine.model.TransactionType
import com.moneyremember.engine.parser.AccessibilityScreenParser
import com.moneyremember.engine.parser.BankSmsParser
import com.moneyremember.engine.parser.WeChatNotificationParser
import com.moneyremember.engine.parser.WeChatWalletDetailParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Field bugs reported on v1.7.1 (names and card numbers are placeholders). */
class AccuracyRegressionTest {

    private val now = 1_795_752_000_000L // 2026-11-27 12:00 +08:00

    private fun sms(body: String) = BankSmsParser.parse(RawSmsEvent(sender = "95533", body = body, timestampMillis = now))

    @Test
    fun `wallet withdrawal deposit is an own-account transfer into the card, not an expense`() {
        val tx = sms("【建设银行】张三于11月29日10:29向您账户1234支付机构提现存入207.95元,可用余额401.15元。")
        assertNotNull(tx)
        assertEquals(TransactionType.TRANSFER, tx!!.type)
        assertEquals(20_795L, tx.amountCents)
        assertEquals(40_115L, tx.balanceAfterCents)
        assertEquals("1234", tx.cardTail)
        assertTrue(tx.transferToAccount.contains("1234"), tx.transferToAccount)
        // "支付机构" does not say WeChat or Alipay: the wallet side stays unknown instead of being guessed
        assertEquals("", tx.transferFromAccount)
        assertTrue(tx.merchant.contains("提现"), tx.merchant)
    }

    @Test
    fun `named wallet withdrawal and top-up get both legs`() {
        val withdrawal = sms("【招商银行】您账户1234于11月29日10:29收款人民币207.95元，备注：财付通-微信零钱提现，余额401.15元")
        assertEquals(TransactionType.TRANSFER, withdrawal!!.type)
        assertEquals("微信零钱", withdrawal.transferFromAccount)
        assertTrue(withdrawal.transferToAccount.contains("1234"))

        val topUp = sms("【招商银行】您账户1234于11月29日10:29快捷支付207.95元，备注：财付通-零钱充值，余额401.15元")
        assertEquals(TransactionType.TRANSFER, topUp!!.type)
        assertTrue(topUp.transferFromAccount.contains("1234"))
        assertEquals("微信零钱", topUp.transferToAccount)

        // Buying phone credit is spending, not a wallet top-up
        val phoneCredit = sms("【招商银行】您账户1234于11月29日10:29快捷支付35.00元，备注：支付宝-话费充值，余额401.15元")
        assertEquals(TransactionType.EXPENSE, phoneCredit!!.type)
    }

    @Test
    fun `direction ignores who-paid labels and honours 向您`() {
        assertEquals(
            TransactionType.INCOME,
            sms("【建设银行】动账提醒 您尾号1234的储蓄账户11月29日10时29分收入人民币207.95元。点击查看>>")!!.type
        )
        assertEquals(
            TransactionType.INCOME,
            sms("【招商银行】您账户1234于11月29日10:29入账人民币207.95元，付款方：财付通支付科技有限公司")!!.type
        )
        assertEquals(TransactionType.INCOME, sms("【工商银行】张三向您尾号1234的账户转账207.95元，余额401.15元")!!.type)
        assertEquals(
            TransactionType.EXPENSE,
            sms("【工商银行】您尾号1234卡11月29日10:29网银转账207.95元，收款人张三，余额401.15元")!!.type
        )
        assertEquals(
            TransactionType.EXPENSE,
            sms("【招商银行】您账户1234于11月29日10:29向张三转账207.95元，预计2小时内到账")!!.type
        )
        assertEquals(TransactionType.REFUND, sms("【建设银行】您尾号1234信用卡11月29日消费撤销人民币207.95元")!!.type)
        // Existing behaviour stays: plain quick-pay is spending, payroll is income
        assertEquals(
            TransactionType.EXPENSE,
            sms("【招商银行】您账户1234于11月27日12:05通过财付通快捷支付人民币42.80元，当前余额5,600.20元。")!!.type
        )
        assertEquals(
            TransactionType.INCOME,
            sms("【中国工商银行】您尾号8899储蓄卡11月25日10:00代发工资收入人民币15,800.00元，可用余额26,300.00元。")!!.type
        )
    }

    @Test
    fun `credit-card alert with 可用额度 is recorded while limit notices stay ignored`() {
        val tx = sms("【中信银行】您尾号1234的中信卡于11月29日10:29在美团消费人民币35.00元，可用额度12,345.00元")
        assertNotNull(tx)
        assertEquals(TransactionType.EXPENSE, tx!!.type)
        assertEquals(3_500L, tx.amountCents)
        assertNull(sms("【中信银行】恭喜您，您的信用卡额度已提升至50,000.00元"))
        assertNull(sms("【招商银行】您在XX酒店支付预授权人民币500.00元，可用额度9,500.00元"))
    }

    @Test
    fun `bank of china keeps its name and balance wording variants are not taken as the amount`() {
        val boc = sms("【中国银行】您的借记卡账户1234，于11月29日10:29网上支付人民币35.00元，交易后余额401.15元")
        assertTrue(boc!!.accountHint.startsWith("中国银行"), boc.accountHint)
        assertEquals(40_115L, boc.balanceAfterCents)

        val tx = sms("【招商银行】您账户1234于11月29日支出207.95元，余额为人民币401.15元")
        assertEquals(20_795L, tx!!.amountCents)
        assertEquals(40_115L, tx.balanceAfterCents)
    }

    @Test
    fun `alipay home page with a past payment preview is never recorded`() {
        val homeTokens = listOf(
            "松开刷新", "厦门", "晴 18℃", "搜索框", "搜索", "移民局12367", "更多操作", "扫一扫", "收付款", "出行",
            "顺风行", "卡包", "转账", "余额宝", "花呗", "最近消息", "293条新消息", "蚂蚁森林",
            "厦门市集美区某文具店", "付款成功 ¥5.00", "13小时前", "为你推荐", "推荐", "理财", "视频", "消息", "我的"
        )
        val event = RawAccessibilityEvent(
            packageName = AccessibilityScreenParser.PACKAGE_ALIPAY,
            className = "com.eg.android.AlipayGphone.AlipayLogin",
            screenTexts = homeTokens,
            timestampMillis = now
        )
        assertNull(AccessibilityScreenParser.parse(event))
        assertFalse(AccessibilityScreenParser.isPotentiallyPayScreen(event))
        // Even a single preview line with a relative time is treated as a feed
        assertTrue(AccessibilityScreenParser.isAlipayHomeOrFeedScreen(listOf("付款成功", "¥5.00", "13小时前")))
    }

    @Test
    fun `transfer legs merge and move both balances`() {
        // Bank app push (INCOME into the card) and the SMS (TRANSFER, wallet unknown) describe the same withdrawal
        val pushLegs = TransferLegs.of(TransactionType.INCOME, "建设银行(1234)", null, null)
        val smsLegs = TransferLegs(from = "", to = "建设银行(1234)")
        val walletLegs = TransferLegs(from = "微信零钱", to = "")
        val merged = TransferLegs.merge(TransferLegs.merge(pushLegs, smsLegs), walletLegs)
        assertEquals(TransferLegs(from = "微信零钱", to = "建设银行(1234)"), merged)

        val deltas = BalanceEffects.deltas(TransactionType.TRANSFER, 20_795L, "建设银行(1234)", merged)
        assertEquals(mapOf("微信零钱" to -20_795L, "建设银行(1234)" to 20_795L), deltas)
        // Legacy transfer without legs (e.g. credit-card repayment) still moves nothing
        assertEquals(emptyMap<String, Long>(), BalanceEffects.deltas(TransactionType.TRANSFER, 100L, "招商银行(1234)", TransferLegs()))
        assertEquals(mapOf("微信零钱" to -100L), BalanceEffects.deltas(TransactionType.EXPENSE, 100L, "微信零钱", TransferLegs()))
        // Contradictory side (same account on both ends) is dropped
        assertEquals(TransferLegs(from = "", to = "A"), TransferLegs.merge(TransferLegs(from = "A"), TransferLegs(to = "A")))
    }

    @Test
    fun `only fresh information moves a balance`() {
        val occurred = now - 60_000L
        assertTrue(BalanceFreshness.isLiveCapture(CaptureSource.NOTIFICATION, occurred, now))
        // Opening an old 退还 detail page 3 hours later is history, not news
        assertFalse(BalanceFreshness.isLiveCapture(CaptureSource.OCR, now - 3 * 3_600_000L, now))
        assertFalse(BalanceFreshness.isLiveCapture(CaptureSource.BILL_IMPORT, occurred, now))
        assertTrue(BalanceFreshness.isLiveCapture(CaptureSource.MANUAL, now - 7 * 86_400_000L, now))
        // A balance snapshot taken after the transaction already includes it
        assertFalse(BalanceFreshness.legApplies(occurred, accountAsOfMillis = now))
        assertTrue(BalanceFreshness.legApplies(occurred, accountAsOfMillis = occurred - 1))
        assertTrue(BalanceFreshness.acceptsSnapshot(now, accountAsOfMillis = now - 1))
        assertFalse(BalanceFreshness.acceptsSnapshot(now - 10_000L, accountAsOfMillis = now))
    }

    @Test
    fun `deduplicator merges bank withdrawal sms with wechat withdrawal notification into both transfer legs`() {
        val bankSms = sms("【建设银行】张三于11月29日10:29向您账户1234支付机构提现存入207.95元,可用余额401.15元。")!!
        val existing = ExistingRecordSnapshot(
            id = 1L,
            amountCents = bankSms.amountCents,
            type = bankSms.type,
            platform = bankSms.platform,
            merchant = bankSms.merchant,
            accountHint = bankSms.accountHint,
            cardTail = bankSms.cardTail,
            balanceAfterCents = bankSms.balanceAfterCents,
            occurredAtMillis = bankSms.occurredAtMillis,
            sources = setOf(bankSms.captureSource),
            originChannels = setOf(bankSms.originChannel),
            transferFromAccount = bankSms.transferFromAccount,
            transferToAccount = bankSms.transferToAccount
        )
        val wechatNotif = WeChatNotificationParser.parse(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "零钱提现已到账，提现金额207.95元",
                timestampMillis = now + 15_000L
            )
        )!!
        assertEquals(TransactionType.TRANSFER, wechatNotif.type)
        assertEquals("微信零钱", wechatNotif.transferFromAccount)

        val decision = TransactionDeduplicator.evaluate(wechatNotif, listOf(existing))
        assertTrue(decision is DeduplicationDecision.MergeWithExisting, "decision=$decision")
        val merge = decision as DeduplicationDecision.MergeWithExisting
        assertEquals("微信零钱", merge.mergedTransferFromAccount)
        assertTrue(merge.mergedTransferToAccount.contains("1234"), merge.mergedTransferToAccount)
    }

    @Test
    fun `wallet detail parser sets transfer legs and tracks timestamp of newest balance`() {
        val event = RawAccessibilityEvent(
            packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
            className = "com.tencent.mm.framework.app.UIPageFragmentActivity",
            screenTexts = listOf(
                "零钱明细",
                "零钱提现", "11月27日 11:30", "-207.95", "余额 50.00",
                "转入零钱通", "11月27日 10:00", "-100.00", "余额 257.95"
            ),
            timestampMillis = now
        )
        val batch = WeChatWalletDetailParser.parse(event)
        assertNotNull(batch)
        assertEquals(5_000L, batch!!.latestBalanceCents)
        assertNotNull(batch.latestBalanceAtMillis)
        assertEquals(2, batch.transactions.size)
        val withdrawal = batch.transactions[0]
        assertEquals(TransactionType.TRANSFER, withdrawal.type)
        assertEquals("微信零钱", withdrawal.transferFromAccount)
        assertEquals("", withdrawal.transferToAccount)
        val lqt = batch.transactions[1]
        assertEquals(TransactionType.TRANSFER, lqt.type)
        assertEquals("微信零钱", lqt.transferFromAccount)
        assertEquals("微信零钱通", lqt.transferToAccount)
        assertTrue(batch.latestBalanceAtMillis!! > lqt.occurredAtMillis)
    }
}
