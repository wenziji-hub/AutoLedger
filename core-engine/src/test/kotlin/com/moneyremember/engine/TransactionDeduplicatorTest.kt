package com.moneyremember.engine

import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.CategoryRule
import com.moneyremember.engine.model.DeduplicationDecision
import com.moneyremember.engine.model.ExistingRecordSnapshot
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.TransactionType
import com.moneyremember.engine.rules.AutoCategorizer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TransactionDeduplicatorTest {

    private val engine = CaptureEngine()
    private val baseTime = 1_764_216_000_000L

    @Test
    fun `cross-source wechat accessibility and bank sms merge and enrich fields`() {
        val existing = ExistingRecordSnapshot(
            id = 101L,
            amountCents = 3850L,
            type = TransactionType.EXPENSE,
            platform = PaymentPlatform.WECHAT,
            merchant = "瑞幸咖啡",
            accountHint = "微信支付",
            occurredAtMillis = baseTime,
            sources = setOf(CaptureSource.ACCESSIBILITY)
        )

        val smsCandidate = ParsedTransaction(
            amountCents = 3850L,
            type = TransactionType.EXPENSE,
            platform = PaymentPlatform.WECHAT,
            captureSource = CaptureSource.BANK_SMS,
            merchant = "微信支付(财付通)",
            accountHint = "招商银行储蓄卡(1234)",
            cardTail = "1234",
            balanceAfterCents = 950000L,
            occurredAtMillis = baseTime + 12_000L
        )

        val decision = engine.evaluateDeduplication(smsCandidate, listOf(existing))
        assertTrue(decision is DeduplicationDecision.MergeWithExisting)
        val merge = decision as DeduplicationDecision.MergeWithExisting
        assertEquals(101L, merge.existingId)
        assertEquals("瑞幸咖啡", merge.mergedMerchant)
        assertEquals("招商银行储蓄卡(1234)", merge.mergedAccountHint)
        assertEquals("1234", merge.mergedCardTail)
        assertEquals(950000L, merge.mergedBalanceAfterCents)
        assertEquals(CaptureSource.BANK_SMS, merge.addedSource)
    }

    @Test
    fun `same accessibility screen firing twice within 5s is ignored as duplicate`() {
        val existing = ExistingRecordSnapshot(
            id = 202L,
            amountCents = 1850L,
            type = TransactionType.EXPENSE,
            platform = PaymentPlatform.WECHAT,
            merchant = "瑞幸咖啡",
            accountHint = "微信零钱",
            occurredAtMillis = baseTime,
            sources = setOf(CaptureSource.ACCESSIBILITY)
        )

        val repeat = ParsedTransaction(
            amountCents = 1850L,
            type = TransactionType.EXPENSE,
            platform = PaymentPlatform.WECHAT,
            captureSource = CaptureSource.ACCESSIBILITY,
            merchant = "瑞幸咖啡",
            accountHint = "微信零钱",
            occurredAtMillis = baseTime + 4_000L
        )

        val decision = engine.evaluateDeduplication(repeat, listOf(existing))
        assertTrue(decision is DeduplicationDecision.IgnoreDuplicate)
    }

    @Test
    fun `distinct trade numbers with identical amount are NOT merged`() {
        val existing = ExistingRecordSnapshot(
            id = 303L,
            amountCents = 200L,
            type = TransactionType.EXPENSE,
            platform = PaymentPlatform.WECHAT,
            merchant = "深圳地铁",
            accountHint = "微信零钱",
            tradeNo = "ORDER_0000000000000001",
            occurredAtMillis = baseTime,
            sources = setOf(CaptureSource.BILL_IMPORT)
        )

        val secondRide = ParsedTransaction(
            amountCents = 200L,
            type = TransactionType.EXPENSE,
            platform = PaymentPlatform.WECHAT,
            captureSource = CaptureSource.BILL_IMPORT,
            merchant = "深圳地铁",
            accountHint = "微信零钱",
            tradeNo = "ORDER_0000000000000002",
            occurredAtMillis = baseTime + 20_000L
        )

        val decision = engine.evaluateDeduplication(secondRide, listOf(existing))
        assertTrue(decision is DeduplicationDecision.InsertNew)
    }

    @Test
    fun `different bank card tails prevent accidental merge`() {
        val existing = ExistingRecordSnapshot(
            id = 404L,
            amountCents = 5000L,
            type = TransactionType.EXPENSE,
            platform = PaymentPlatform.BANK_CARD,
            merchant = "招商银行消费",
            accountHint = "招商银行(1234)",
            cardTail = "1234",
            occurredAtMillis = baseTime,
            sources = setOf(CaptureSource.BANK_SMS)
        )

        val otherCard = ParsedTransaction(
            amountCents = 5000L,
            type = TransactionType.EXPENSE,
            platform = PaymentPlatform.ALIPAY,
            captureSource = CaptureSource.ACCESSIBILITY,
            merchant = "盒马鲜生",
            accountHint = "工商银行(9988)",
            cardTail = "9988",
            occurredAtMillis = baseTime + 5_000L
        )

        val decision = engine.evaluateDeduplication(otherCard, listOf(existing))
        assertTrue(decision is DeduplicationDecision.InsertNew)
    }

    @Test
    fun `custom user category rules override built-in rules`() {
        val tx = ParsedTransaction(
            amountCents = 5000L,
            type = TransactionType.EXPENSE,
            platform = PaymentPlatform.WECHAT,
            captureSource = CaptureSource.ACCESSIBILITY,
            merchant = "星巴克(团队会议)",
            accountHint = "微信零钱",
            occurredAtMillis = baseTime
        )

        val defaultCat = AutoCategorizer.categorize(tx)
        assertEquals("餐饮美食", defaultCat)

        val customCat = AutoCategorizer.categorize(
            tx,
            customRules = listOf(CategoryRule(keyword = "团队会议", category = "商务报销", priority = 100))
        )
        assertEquals("商务报销", customCat)
    }

    @Test
    fun `generic WeChat placeholder merchants always upgrade to real peer or merchant name on cross-source merge`() {
        val cases = listOf(
            Triple("微信转账收款", TransactionType.INCOME, "孙奇远"),
            Triple("微信收款码收款", TransactionType.INCOME, "李明"),
            Triple("微信红包", TransactionType.INCOME, "老王的红包"),
            Triple("微信转账退还", TransactionType.REFUND, "孙奇远"),
            Triple("微信零钱支出", TransactionType.EXPENSE, "美宜佳便利店"),
            Triple("微信零钱收款", TransactionType.INCOME, "张三")
        )

        for ((idx, triple) in cases.withIndex()) {
            val (genericName, txType, realPeer) = triple
            val existingGeneric = ExistingRecordSnapshot(
                id = 500L + idx,
                amountCents = 2500L,
                type = txType,
                platform = PaymentPlatform.WECHAT,
                merchant = genericName,
                accountHint = "微信零钱",
                occurredAtMillis = baseTime,
                sources = setOf(CaptureSource.OCR)
            )
            val incomingReal = ParsedTransaction(
                amountCents = 2500L,
                type = txType,
                platform = PaymentPlatform.WECHAT,
                captureSource = CaptureSource.ACCESSIBILITY,
                merchant = realPeer,
                accountHint = "微信零钱",
                occurredAtMillis = baseTime + 3_000L
            )

            val upgrade = engine.evaluateDeduplication(incomingReal, listOf(existingGeneric))
            assertTrue(upgrade is DeduplicationDecision.MergeWithExisting, "Expected merge for placeholder '$genericName'")
            assertEquals(realPeer, (upgrade as DeduplicationDecision.MergeWithExisting).mergedMerchant)

            // Reverse order: existing real peer must NEVER be downgraded to generic placeholder!
            val existingReal = existingGeneric.copy(
                merchant = realPeer,
                sources = setOf(CaptureSource.ACCESSIBILITY)
            )
            val incomingGeneric = incomingReal.copy(
                merchant = genericName,
                captureSource = CaptureSource.BILL_IMPORT
            )
            val keepReal = engine.evaluateDeduplication(incomingGeneric, listOf(existingReal))
            assertTrue(keepReal is DeduplicationDecision.MergeWithExisting)
            assertEquals(realPeer, (keepReal as DeduplicationDecision.MergeWithExisting).mergedMerchant)
        }
    }
}
