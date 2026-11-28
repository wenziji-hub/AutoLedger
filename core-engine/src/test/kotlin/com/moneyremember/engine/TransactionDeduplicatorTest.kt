package com.moneyremember.engine

import com.moneyremember.engine.dedup.TransactionDeduplicator
import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.CategoryRule
import com.moneyremember.engine.model.DeduplicationDecision
import com.moneyremember.engine.model.ExistingRecordSnapshot
import com.moneyremember.engine.model.OriginChannels
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.RawAccessibilityEvent
import com.moneyremember.engine.model.RawNotificationEvent
import com.moneyremember.engine.model.RawSmsEvent
import com.moneyremember.engine.model.TransactionType
import com.moneyremember.engine.parser.AccessibilityScreenParser
import com.moneyremember.engine.parser.AlipayNotificationParser
import com.moneyremember.engine.parser.WeChatNotificationParser
import com.moneyremember.engine.parser.WeChatPayServiceCard
import com.moneyremember.engine.parser.WeChatPayServiceCardTracker
import com.moneyremember.engine.rules.AutoCategorizer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDateTime
import java.time.ZoneId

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

    @Test
    fun `wallet detail reconciliation merges 45s minute-rounding gap without duplicating and separates distinct same-minute balances`() {
        // Live Accessibility capture occurred at 18:10:45 (balanceAfterCents = null)
        val liveCapture = ExistingRecordSnapshot(
            id = 601L,
            amountCents = 1000L,
            type = TransactionType.EXPENSE,
            platform = PaymentPlatform.WECHAT,
            merchant = "美宜佳便利店",
            accountHint = "微信零钱",
            balanceAfterCents = null,
            occurredAtMillis = baseTime + 45_000L,
            sources = setOf(CaptureSource.ACCESSIBILITY)
        )

        // 零钱明细 displays minute precision 18:10:00 (delta = 45s > 25s!) with exact balance ¥190.00
        val walletRow1 = ParsedTransaction(
            amountCents = 1000L,
            type = TransactionType.EXPENSE,
            platform = PaymentPlatform.WECHAT,
            captureSource = CaptureSource.ACCESSIBILITY,
            merchant = "美宜佳便利店",
            accountHint = "微信零钱",
            balanceAfterCents = 19000L,
            occurredAtMillis = baseTime
        )
        val mergeDecision = TransactionDeduplicator.evaluate(
            candidate = walletRow1,
            existingRecords = listOf(liveCapture),
            windowMillis = TransactionDeduplicator.BILL_RECONCILE_WINDOW_MILLIS,
            isReconciliation = true
        )
        assertTrue(mergeDecision is DeduplicationDecision.MergeWithExisting, "45s minute-rounding gap must merge during wallet detail reconciliation!")
        assertEquals(601L, (mergeDecision as DeduplicationDecision.MergeWithExisting).existingId)
        assertEquals(19000L, mergeDecision.mergedBalanceAfterCents)

        // Second distinct ¥10.00 payment in the exact same minute (18:10:00) with different post-tx balance ¥180.00
        val liveWithBalance = liveCapture.copy(balanceAfterCents = 19000L)
        val walletRow2 = walletRow1.copy(balanceAfterCents = 18000L)
        val insertSecond = TransactionDeduplicator.evaluate(
            candidate = walletRow2,
            existingRecords = listOf(liveWithBalance),
            windowMillis = TransactionDeduplicator.BILL_RECONCILE_WINDOW_MILLIS,
            isReconciliation = true
        )
        assertTrue(insertSecond is DeduplicationDecision.InsertNew, "Distinct balanceAfterCents in same minute must NOT be dropped as duplicate!")

        // Re-scanning 零钱明细 a second time with identical balanceAfterCents MUST ignore as duplicate
        val rescanRow1 = TransactionDeduplicator.evaluate(
            candidate = walletRow1,
            existingRecords = listOf(liveWithBalance),
            windowMillis = TransactionDeduplicator.BILL_RECONCILE_WINDOW_MILLIS,
            isReconciliation = true
        )
        assertTrue(rescanRow1 is DeduplicationDecision.IgnoreDuplicate, "Identical wallet detail row re-scan must be ignored!")
    }

    @Test
    fun `simultaneous wechat or alipay notification and bank app push notification merge into one record`() {
        // Case 1: WeChat Notification fires first, then Bank App Push Notification (both CaptureSource.NOTIFICATION!)
        val wechatNotif = ExistingRecordSnapshot(
            id = 701L,
            amountCents = 1328L,
            type = TransactionType.EXPENSE,
            platform = PaymentPlatform.WECHAT,
            merchant = "瑞幸咖啡",
            accountHint = "微信零钱",
            occurredAtMillis = baseTime,
            sources = setOf(CaptureSource.NOTIFICATION)
        )
        val ccbPushNotif = ParsedTransaction(
            amountCents = 1328L,
            type = TransactionType.EXPENSE,
            platform = PaymentPlatform.BANK_CARD,
            captureSource = CaptureSource.NOTIFICATION,
            merchant = "建设银行消费",
            accountHint = "建设银行储蓄卡(3086)",
            cardTail = "3086",
            balanceAfterCents = 250000L,
            occurredAtMillis = baseTime + 2_000L
        )

        val merge1 = engine.evaluateDeduplication(ccbPushNotif, listOf(wechatNotif))
        assertTrue(merge1 is DeduplicationDecision.MergeWithExisting, "WeChat NOTIFICATION + Bank App NOTIFICATION must merge instead of inserting twice!")
        val m1 = merge1 as DeduplicationDecision.MergeWithExisting
        assertEquals("瑞幸咖啡", m1.mergedMerchant)
        assertEquals("建设银行储蓄卡(3086)", m1.mergedAccountHint)
        assertEquals("3086", m1.mergedCardTail)
        assertEquals(250000L, m1.mergedBalanceAfterCents)

        // Case 2: Bank App Push Notification arrives FIRST, then Alipay Notification arrives 3s later!
        val ccbExisting = ExistingRecordSnapshot(
            id = 702L,
            amountCents = 2850L,
            type = TransactionType.EXPENSE,
            platform = PaymentPlatform.BANK_CARD,
            merchant = "动账提醒",
            accountHint = "建设银行(3086)",
            cardTail = "3086",
            balanceAfterCents = 247150L,
            occurredAtMillis = baseTime,
            sources = setOf(CaptureSource.NOTIFICATION)
        )
        val alipayNotif = ParsedTransaction(
            amountCents = 2850L,
            type = TransactionType.EXPENSE,
            platform = PaymentPlatform.ALIPAY,
            captureSource = CaptureSource.NOTIFICATION,
            merchant = "美团外卖",
            accountHint = "支付宝",
            occurredAtMillis = baseTime + 3_000L
        )
        val merge2 = engine.evaluateDeduplication(alipayNotif, listOf(ccbExisting))
        assertTrue(merge2 is DeduplicationDecision.MergeWithExisting, "Bank App NOTIFICATION + Alipay NOTIFICATION must merge!")
        val m2 = merge2 as DeduplicationDecision.MergeWithExisting
        assertEquals("美团外卖", m2.mergedMerchant)
        assertEquals("建设银行(3086)", m2.mergedAccountHint)
        assertEquals(247150L, m2.mergedBalanceAfterCents)

        // Case 3: Duplicate Bank App Push (no balance) + SMS App Notification (exact balance) for SAME cardTail 3086
        val ccbNoBalExisting = ccbExisting.copy(balanceAfterCents = null)
        val smsNotifSameTx = ccbPushNotif.copy(
            amountCents = 2850L,
            merchant = "建设银行消费",
            balanceAfterCents = 247150L,
            occurredAtMillis = baseTime + 5_000L
        )
        val merge3 = engine.evaluateDeduplication(smsNotifSameTx, listOf(ccbNoBalExisting))
        assertTrue(
            merge3 is DeduplicationDecision.MergeWithExisting,
            "Duplicate BANK_CARD notifications with identical card tail must merge and enrich balance!"
        )
        assertEquals(247150L, (merge3 as DeduplicationDecision.MergeWithExisting).mergedBalanceAfterCents)

        // Same card, same amount, same balance (exact duplicate resend) -> IgnoreDuplicate
        val resendSameBal = smsNotifSameTx.copy(merchant = "动账提醒", occurredAtMillis = baseTime + 8_000L)
        val ignore3 = engine.evaluateDeduplication(resendSameBal, listOf(ccbExisting))
        assertTrue(
            ignore3 is DeduplicationDecision.IgnoreDuplicate || ignore3 is DeduplicationDecision.MergeWithExisting,
            "Duplicate BANK_CARD notification with identical balance must NOT insert twice!"
        )

        // Two genuinely separate ¥28.50 swipes on the same card have DIFFERENT remaining balances -> InsertNew!
        val secondSwipe = smsNotifSameTx.copy(balanceAfterCents = 244300L, occurredAtMillis = baseTime + 20_000L)
        val insertDistinct = engine.evaluateDeduplication(secondSwipe, listOf(ccbExisting))
        assertTrue(insertDistinct is DeduplicationDecision.InsertNew, "Different post-tx bank balances must NOT collapse two real swipes!")
    }

    @Test
    fun `two distinct WeChat refunds from same peer and amount at different times are BOTH recorded, while re-tapping same refund deduplicates`() {
        // Refund #1 at 12:15:10 (recorded via chat ACCESSIBILITY or OCR)
        val refund1Existing = ExistingRecordSnapshot(
            id = 801L,
            amountCents = 1L,
            type = TransactionType.REFUND,
            platform = PaymentPlatform.WECHAT,
            merchant = "孙奇远",
            accountHint = "微信零钱",
            occurredAtMillis = baseTime,
            sources = setOf(CaptureSource.ACCESSIBILITY)
        )

        // Refund #2 at 12:15:40 (30 seconds later, tapped via RemittanceDetailUI OCR!) -> MUST InsertNew, NOT merge!
        val refund2Candidate = ParsedTransaction(
            amountCents = 1L,
            type = TransactionType.REFUND,
            platform = PaymentPlatform.WECHAT,
            captureSource = CaptureSource.OCR,
            merchant = "孙奇远",
            accountHint = "微信零钱",
            occurredAtMillis = baseTime + 30_000L
        )
        val decision2 = engine.evaluateDeduplication(refund2Candidate, listOf(refund1Existing))
        assertTrue(
            decision2 is DeduplicationDecision.InsertNew,
            "Second WeChat refund 30s later (ACCESSIBILITY vs OCR) must NOT be collapsed into first refund!"
        )

        // Refund #3 at 12:15:18 (only 8 seconds after Refund #1, same OCR source!) -> MUST InsertNew!
        val refund1Ocr = refund1Existing.copy(sources = setOf(CaptureSource.OCR))
        val refund3Candidate = refund2Candidate.copy(occurredAtMillis = baseTime + 8_000L)
        val decision3 = engine.evaluateDeduplication(refund3Candidate, listOf(refund1Ocr))
        assertTrue(
            decision3 is DeduplicationDecision.InsertNew,
            "Second WeChat refund 8s later with distinct timestamp must NOT be collapsed into first refund!"
        )

        // Re-tapping Refund #1 (exact same embedded 退还时间 -> delta == 0s!) -> MUST IgnoreDuplicate!
        val revisitRefund1 = refund2Candidate.copy(occurredAtMillis = baseTime)
        val decisionRevisit = engine.evaluateDeduplication(revisitRefund1, listOf(refund1Ocr))
        assertTrue(
            decisionRevisit is DeduplicationDecision.IgnoreDuplicate,
            "Re-tapping the same Refund #1 (delta=0s) must still deduplicate!"
        )
    }

    /**
     * Stateful in-memory ledger simulator mirroring LedgerRepository.persistCapturedTransaction
     * so we can test realistic multi-platform event storms across arbitrary arrival permutations!
     */
    private fun simulateLedger(events: List<ParsedTransaction>): List<ExistingRecordSnapshot> {
        val db = mutableListOf<ExistingRecordSnapshot>()
        var nextId = 1L
        for (tx in events) {
            val window = db.filter {
                kotlin.math.abs(it.occurredAtMillis - tx.occurredAtMillis) <= TransactionDeduplicator.QUERY_WINDOW_MILLIS ||
                    (!tx.tradeNo.isNullOrBlank() && it.tradeNo == tx.tradeNo)
            }
            when (val decision = engine.evaluateDeduplication(tx, window)) {
                is DeduplicationDecision.InsertNew -> {
                    val t = decision.transaction
                    db.add(
                        ExistingRecordSnapshot(
                            id = nextId++,
                            amountCents = t.amountCents,
                            type = t.type,
                            platform = t.platform,
                            merchant = t.merchant,
                            accountHint = t.accountHint,
                            tradeNo = t.tradeNo,
                            cardTail = t.cardTail,
                            balanceAfterCents = t.balanceAfterCents,
                            occurredAtMillis = t.occurredAtMillis,
                            sources = setOf(t.captureSource),
                            originChannels = setOf(t.originChannel).filter { it.isNotBlank() }.toSet()
                        )
                    )
                }
                is DeduplicationDecision.MergeWithExisting -> {
                    val idx = db.indexOfFirst { it.id == decision.existingId }
                    if (idx >= 0) {
                        val existing = db[idx]
                        db[idx] = existing.copy(
                            type = decision.mergedType ?: existing.type,
                            platform = decision.mergedPlatform ?: existing.platform,
                            merchant = decision.mergedMerchant,
                            accountHint = decision.mergedAccountHint,
                            tradeNo = decision.mergedTradeNo,
                            cardTail = decision.mergedCardTail,
                            balanceAfterCents = decision.mergedBalanceAfterCents,
                            sources = existing.sources + decision.addedSource,
                            originChannels = existing.originChannels + setOf(decision.addedOriginChannel).filter { it.isNotBlank() }
                        )
                    }
                }
                is DeduplicationDecision.IgnoreDuplicate -> Unit
            }
        }
        return db
    }

    @Test
    fun `7-platform single payment storm collapses into 1 enriched record regardless of arrival order`() {
        val meituanNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.sankuai.meituan",
                title = "美团外卖",
                content = "您已成功支付35.00元",
                timestampMillis = baseTime
            )
        )!!
        val wechatOcr = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = listOf("支付成功", "美团点评", "¥35.00", "完成"),
                timestampMillis = baseTime + 2_000L
            ),
            captureSource = CaptureSource.OCR
        )!!
        val unionpayNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.unionpay",
                title = "云闪付",
                content = "您尾号1234卡消费35.00元",
                timestampMillis = baseTime + 5_000L
            )
        )!!
        val wechatNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付凭证：向美团点评付款￥35.00",
                timestampMillis = baseTime + 18_000L
            )
        )!!
        val cmbPushNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = "cmb.pb",
                title = "动账提醒",
                content = "您尾号1234储蓄卡通过财付通消费人民币35.00元，余额9,500.00元。",
                timestampMillis = baseTime + 22_000L
            )
        )!!
        val xiaomiSmsNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.xiaomi.mms",
                title = "95555",
                content = "【招商银行】您尾号1234储蓄卡11月28日财付通消费人民币35.00元，余额9,500.00元。",
                timestampMillis = baseTime + 45_000L
            )
        )!!
        val bankSmsBroadcast = engine.parseBankSms(
            RawSmsEvent(
                sender = "95555",
                body = "【招商银行】您尾号1234储蓄卡11月28日财付通消费人民币35.00元，余额9,500.00元。",
                timestampMillis = baseTime + 48_000L
            )
        )!!

        val permutations = listOf(
            listOf(meituanNotif, wechatOcr, unionpayNotif, wechatNotif, cmbPushNotif, xiaomiSmsNotif, bankSmsBroadcast),
            listOf(cmbPushNotif, xiaomiSmsNotif, unionpayNotif, meituanNotif, wechatNotif, wechatOcr, bankSmsBroadcast),
            listOf(unionpayNotif, wechatNotif, bankSmsBroadcast, cmbPushNotif, wechatOcr, meituanNotif, xiaomiSmsNotif),
            listOf(wechatOcr, wechatNotif, cmbPushNotif, xiaomiSmsNotif, unionpayNotif, meituanNotif, bankSmsBroadcast)
        )

        for ((idx, order) in permutations.withIndex()) {
            val result = simulateLedger(order)
            assertEquals(1, result.size, "Permutation #$idx must produce EXACTLY 1 record, got: $result")
            val row = result.single()
            assertEquals(3500L, row.amountCents)
            assertEquals(TransactionType.EXPENSE, row.type)
            assertEquals(PaymentPlatform.WECHAT, row.platform, "Permutation #$idx should upgrade platform to WECHAT")
            assertEquals("1234", row.cardTail)
            assertEquals(950000L, row.balanceAfterCents)
            assertTrue(row.accountHint.contains("招商银行") && row.accountHint.contains("1234"))
            assertTrue(row.merchant in setOf("美团外卖", "美团点评"), "Merchant should stay specific, got ${row.merchant}")
        }
    }

    @Test
    fun `alipay plus icbc push plus sms app notif plus unionpay all via NOTIFICATION merge into 1 record even with 95s lag`() {
        val alipayNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
                title = "支付宝交易提醒",
                content = "你已成功向盒马鲜生付款28.00元",
                timestampMillis = baseTime
            )
        )!!
        val unionpayNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.unionpay",
                title = "云闪付",
                content = "动账通知：尾号8899卡消费28.00元",
                timestampMillis = baseTime + 6_000L
            )
        )!!
        // BankSmsParser sets platform = ALIPAY because "支付宝" appears in body!
        val icbcPush = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.icbc",
                title = "动账提醒",
                content = "您尾号8899卡快捷支付(支付宝)支出28.00元，余额800.00元。",
                timestampMillis = baseTime + 15_000L
            )
        )!!
        val smsAppNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.xiaomi.mms",
                title = "95588",
                content = "【工商银行】您尾号8899卡快捷支付(支付宝)支出28.00元，余额800.00元。",
                timestampMillis = baseTime + 95_000L
            )
        )!!

        val result = simulateLedger(listOf(alipayNotif, unionpayNotif, icbcPush, smsAppNotif))
        assertEquals(1, result.size, "All 4 notifications across Alipay/UnionPay/ICBC/SMS must collapse to 1 record!")
        val row = result.single()
        assertEquals("盒马鲜生", row.merchant)
        assertEquals(PaymentPlatform.ALIPAY, row.platform)
        assertEquals("8899", row.cardTail)
        assertEquals(80000L, row.balanceAfterCents)
    }

    @Test
    fun `wechat pay notification and collect assistant notification 15s apart merge and upgrade payer name`() {
        val payNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付收款50.00元",
                timestampMillis = baseTime
            )
        )!!
        val assistantNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信收款助手",
                content = "收款到账50.00元，付款方：张三",
                timestampMillis = baseTime + 15_000L
            )
        )!!

        val result = simulateLedger(listOf(payNotif, assistantNotif))
        assertEquals(1, result.size, "微信支付 + 微信收款助手 15s apart must merge into 1 record!")
        assertEquals("张三", result.single().merchant)
        assertEquals(TransactionType.INCOME, result.single().type)
    }

    @Test
    fun `wechat brand name on OCR screen merges with legal entity name on push notification and 4min-old service chat card`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val payMillis = LocalDateTime.of(2026, 11, 28, 18, 10, 55).atZone(zone).toInstant().toEpochMilli()

        val ocrTx = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = listOf("支付成功", "肯德基", "¥35.00", "完成"),
                timestampMillis = payMillis
            ),
            captureSource = CaptureSource.OCR
        )!!
        val pushTx = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付凭证：向百胜餐饮(广东)有限公司付款￥35.00，使用零钱支付",
                timestampMillis = payMillis + 14_000L
            )
        )!!
        // User opens 「微信支付」 service chat 1 minute later; card sits under 4-minute-old divider "下午6:07" (18:07:00)!
        val serviceCardTx = WeChatPayServiceCardTracker.parseSingleCard(
            card = WeChatPayServiceCard(
                cardTitle = "微信支付凭证",
                tokens = listOf("微信支付凭证", "付款金额", "￥35.00", "收款方", "百胜餐饮(广东)有限公司", "付款方式", "零钱"),
                timeDividerAbove = "下午6:07"
            ),
            timestampMillis = payMillis + 65_000L,
            zoneId = zone
        )!!

        val result = simulateLedger(listOf(ocrTx, pushTx, serviceCardTx))
        assertEquals(1, result.size, "WeChat OCR + legal-entity Push + 4min-divider Service Card must collapse into 1 record!")
        assertEquals("肯德基", result.single().merchant)
    }

    @Test
    fun `jd plus alipay and pdd plus wechat cross-platform checkouts collapse to 1 record each`() {
        val jdScreen = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_JD,
                screenTexts = listOf("支付成功", "京东超市", "￥88.00", "完成"),
                timestampMillis = baseTime
            )
        )!!
        val alipayNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
                title = "支付宝交易提醒",
                content = "你已成功向网银在线付款88.00元，使用花呗",
                timestampMillis = baseTime + 4_000L
            )
        )!!
        val jdRes = simulateLedger(listOf(jdScreen, alipayNotif))
        assertEquals(1, jdRes.size)
        assertEquals("京东超市", jdRes.single().merchant)
        assertEquals("支付宝花呗", jdRes.single().accountHint)
        assertEquals(PaymentPlatform.ALIPAY, jdRes.single().platform)

        val pddScreen = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_PDD,
                screenTexts = listOf("下单并支付成功", "拼多多官方店", "￥19.90"),
                timestampMillis = baseTime + 10_000L
            )
        )!!
        val wechatNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付凭证：向上海寻梦信息技术有限公司付款￥19.90",
                timestampMillis = baseTime + 13_000L
            )
        )!!
        val pddRes = simulateLedger(listOf(pddScreen, wechatNotif))
        assertEquals(1, pddRes.size)
        assertEquals(PaymentPlatform.WECHAT, pddRes.single().platform)
    }

    @Test
    fun `wechat withdrawal TRANSFER and bank sms INCOME merge cleanly keeping TRANSFER`() {
        val withdrawNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "零钱提现已到账500.00元至招商银行(1234)",
                timestampMillis = baseTime
            )
        )!!
        val bankIncomeSms = engine.parseBankSms(
            RawSmsEvent(
                sender = "95555",
                body = "【招商银行】您尾号1234储蓄卡11月28日财付通入账人民币500.00元，余额10,500.00元。",
                timestampMillis = baseTime + 20_000L
            )
        )!!

        // Order 1: WeChat TRANSFER first, then Bank INCOME
        val res1 = simulateLedger(listOf(withdrawNotif, bankIncomeSms))
        assertEquals(1, res1.size)
        assertEquals(TransactionType.TRANSFER, res1.single().type)
        assertEquals(1050000L, res1.single().balanceAfterCents)

        // Order 2: Bank INCOME first, then WeChat TRANSFER -> MUST upgrade type to TRANSFER!
        val res2 = simulateLedger(listOf(bankIncomeSms, withdrawNotif))
        assertEquals(1, res2.size)
        assertEquals(TransactionType.TRANSFER, res2.single().type)
        assertEquals(1050000L, res2.single().balanceAfterCents)
    }

    @Test
    fun `wechat bank service notice and alipay notification for same bank card merge into 1 Alipay record`() {
        val alipayNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
                title = "支付宝交易提醒",
                content = "你已成功向星巴克付款36.00元",
                timestampMillis = baseTime
            )
        )!!
        val wechatServiceBankAlert = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "服务通知",
                content = "招商银行储蓄卡(1234)支出36.00元",
                timestampMillis = baseTime + 4_000L
            )
        )!!

        val res = simulateLedger(listOf(wechatServiceBankAlert, alipayNotif))
        assertEquals(1, res.size)
        assertEquals(PaymentPlatform.ALIPAY, res.single().platform)
        assertEquals("星巴克", res.single().merchant)
        assertEquals("1234", res.single().cardTail)
    }

    @Test
    fun `two genuinely separate same-amount multi-platform payments 40s apart produce EXACTLY 2 clean records`() {
        // Payment #1 at T=0s: ¥18.50 at 瑞幸咖啡 on CMB 1234 (remaining balance ¥9,500.00)
        val p1Ocr = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = listOf("支付成功", "瑞幸咖啡", "¥18.50", "完成"),
                timestampMillis = baseTime
            ),
            captureSource = CaptureSource.OCR
        )!!
        val p1WechatNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付凭证：向瑞幸咖啡付款￥18.50",
                timestampMillis = baseTime + 2_000L
            )
        )!!
        val p1CmbPush = engine.parseNotification(
            RawNotificationEvent(
                packageName = "cmb.pb",
                title = "动账提醒",
                content = "您尾号1234储蓄卡财付通消费人民币18.50元，余额9,500.00元。",
                timestampMillis = baseTime + 6_000L
            )
        )!!
        val p1Sms = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.xiaomi.mms",
                title = "95555",
                content = "【招商银行】您尾号1234储蓄卡财付通消费人民币18.50元，余额9,500.00元。",
                timestampMillis = baseTime + 12_000L
            )
        )!!

        // Payment #2 at T+40s: ANOTHER ¥18.50 at 星巴克 (or even same store!) on CMB 1234 (remaining balance ¥9,481.50)
        val t2 = baseTime + 40_000L
        val p2Ocr = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = listOf("支付成功", "瑞幸咖啡", "¥18.50", "完成"),
                timestampMillis = t2
            ),
            captureSource = CaptureSource.OCR
        )!!
        val p2WechatNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付凭证：向瑞幸咖啡付款￥18.50",
                timestampMillis = t2 + 2_000L
            )
        )!!
        // Even if UnionPay ONLY fired on Payment #2 (never seen on Payment #1!), it MUST attach to Payment #2 (2s away), NOT Payment #1 (42s away)!
        val p2Unionpay = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.unionpay",
                title = "云闪付",
                content = "您尾号1234卡消费18.50元",
                timestampMillis = t2 + 3_000L
            )
        )!!
        val p2CmbPush = engine.parseNotification(
            RawNotificationEvent(
                packageName = "cmb.pb",
                title = "动账提醒",
                content = "您尾号1234储蓄卡财付通消费人民币18.50元，余额9,481.50元。",
                timestampMillis = t2 + 7_000L
            )
        )!!
        val p2Sms = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.xiaomi.mms",
                title = "95555",
                content = "【招商银行】您尾号1234储蓄卡财付通消费人民币18.50元，余额9,481.50元。",
                timestampMillis = t2 + 15_000L
            )
        )!!

        val result = simulateLedger(listOf(p1Ocr, p1WechatNotif, p1CmbPush, p1Sms, p2Ocr, p2WechatNotif, p2Unionpay, p2CmbPush, p2Sms))
        assertEquals(2, result.size, "Two separate multi-platform payments 40s apart must produce EXACTLY 2 records!")
        assertEquals(950000L, result[0].balanceAfterCents)
        assertEquals(948150L, result[1].balanceAfterCents)
        assertTrue(OriginChannels.cardRailNotif("com.unionpay") in result[1].originChannels, "UnionPay on Payment #2 must attach to Payment #2, not Payment #1!")
    }

    @Test
    fun `legacy snapshots without originChannels still merge WeChat notif with delayed Bank SMS notif parsed as WECHAT`() {
        // Simulates pre-v2 DB rows where originChannels is emptySet()!
        val legacyWechatNotif = ExistingRecordSnapshot(
            id = 901L,
            amountCents = 3850L,
            type = TransactionType.EXPENSE,
            platform = PaymentPlatform.WECHAT,
            merchant = "瑞幸咖啡",
            accountHint = "微信零钱",
            occurredAtMillis = baseTime,
            sources = setOf(CaptureSource.NOTIFICATION),
            originChannels = emptySet()
        )
        // Bank SMS app notification parsed with platform=WECHAT, captureSource=NOTIFICATION, 45s later, no originChannel!
        val bankSmsNotifNoOrigin = ParsedTransaction(
            amountCents = 3850L,
            type = TransactionType.EXPENSE,
            platform = PaymentPlatform.WECHAT,
            captureSource = CaptureSource.NOTIFICATION,
            merchant = "微信支付(财付通)",
            accountHint = "招商银行储蓄卡(1234)",
            cardTail = "1234",
            balanceAfterCents = 1234567L,
            occurredAtMillis = baseTime + 45_000L,
            originChannel = ""
        )

        val decision = engine.evaluateDeduplication(bankSmsNotifNoOrigin, listOf(legacyWechatNotif))
        assertTrue(decision is DeduplicationDecision.MergeWithExisting, "Legacy snapshot + delayed Bank SMS notif (both WECHAT+NOTIFICATION) must merge!")
        val merged = decision as DeduplicationDecision.MergeWithExisting
        assertEquals("瑞幸咖啡", merged.mergedMerchant)
        assertEquals("招商银行储蓄卡(1234)", merged.mergedAccountHint)
        assertEquals(1234567L, merged.mergedBalanceAfterCents)
    }

    @Test
    fun `reconciled service card on payment 1 never swallows distinct payment 2 within 6 minutes`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val t1 = LocalDateTime.of(2026, 11, 28, 18, 0, 0).atZone(zone).toInstant().toEpochMilli()

        val p1Ocr = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = listOf("支付成功", "瑞幸咖啡", "¥10.00", "完成"),
                timestampMillis = t1
            ),
            captureSource = CaptureSource.OCR
        )!!
        val p1ServiceCard = WeChatPayServiceCardTracker.parseSingleCard(
            card = WeChatPayServiceCard(
                cardTitle = "微信支付凭证",
                tokens = listOf("微信支付凭证", "付款金额", "￥10.00", "收款方", "瑞幸咖啡", "付款方式", "零钱"),
                timeDividerAbove = "下午6:00"
            ),
            timestampMillis = t1 + 30_000L,
            zoneId = zone
        )!!

        // Payment #2: 3 minutes later, DIFFERENT merchant "美宜佳便利店", SAME ¥10.00!
        val p2Ocr = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = listOf("支付成功", "美宜佳便利店", "¥10.00", "完成"),
                timestampMillis = t1 + 180_000L
            ),
            captureSource = CaptureSource.OCR
        )!!

        val res = simulateLedger(listOf(p1Ocr, p1ServiceCard, p2Ocr))
        assertEquals(2, res.size, "Payment #2 (3min later, different merchant) must NEVER be swallowed by Payment #1's service card!")
        assertEquals("瑞幸咖啡", res[0].merchant)
        assertEquals("美宜佳便利店", res[1].merchant)

        // Also: if Payment #1 only had OCR (no service card yet) and Payment #2 was missed by OCR
        // and only captured as a service card 4 minutes later with an unrelated non-corporate merchant:
        val p2ServiceCardOnly = WeChatPayServiceCardTracker.parseSingleCard(
            card = WeChatPayServiceCard(
                cardTitle = "微信支付凭证",
                tokens = listOf("微信支付凭证", "付款金额", "￥10.00", "收款方", "美宜佳便利店", "付款方式", "零钱"),
                timeDividerAbove = "下午6:04"
            ),
            timestampMillis = t1 + 250_000L,
            zoneId = zone
        )!!
        val res2 = simulateLedger(listOf(p1Ocr, p2ServiceCardOnly))
        assertEquals(2, res2.size, "Unrelated merchant service card 4min later must NOT collapse into Payment #1!")
    }

    @Test
    fun `service card under 8-minute-old chat divider reconciles cleanly with matching live capture`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val payMillis = LocalDateTime.of(2026, 11, 28, 18, 0, 10).atZone(zone).toInstant().toEpochMilli()

        val liveNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付凭证：向瑞幸咖啡付款￥35.00，使用零钱支付",
                timestampMillis = payMillis
            )
        )!!
        // Card sits under an earlier 5-min cluster divider "下午5:52" (8m10s before payMillis!)
        val serviceCard = WeChatPayServiceCardTracker.parseSingleCard(
            card = WeChatPayServiceCard(
                cardTitle = "微信支付凭证",
                tokens = listOf("微信支付凭证", "付款金额", "￥35.00", "收款方", "瑞幸咖啡", "付款方式", "零钱"),
                timeDividerAbove = "下午5:52"
            ),
            timestampMillis = payMillis + 5 * 60 * 1000L,
            zoneId = zone
        )!!

        // Simulate repository using TransactionDeduplicator.queryWindowFor(candidate)
        val queryWin = TransactionDeduplicator.queryWindowFor(serviceCard)
        assertTrue(kotlin.math.abs(liveNotif.occurredAtMillis - serviceCard.occurredAtMillis) <= queryWin)
        val existingSnap = ExistingRecordSnapshot(
            id = 1L,
            amountCents = liveNotif.amountCents,
            type = liveNotif.type,
            platform = liveNotif.platform,
            merchant = liveNotif.merchant,
            accountHint = liveNotif.accountHint,
            occurredAtMillis = liveNotif.occurredAtMillis,
            sources = setOf(liveNotif.captureSource),
            originChannels = setOf(liveNotif.originChannel)
        )
        val decision = engine.evaluateDeduplication(serviceCard, listOf(existingSnap))
        assertTrue(decision is DeduplicationDecision.MergeWithExisting, "8m10s older divider card for same merchant must reconcile, got $decision")
    }

    @Test
    fun `explicit WeChat vs Alipay wallet conflict is never collapsed across bank SMS or bank push`() {
        // Case A: Alipay notification followed 30s later by CMB Bank SMS explicitly stating 财付通 (WeChat)
        val alipayNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
                title = "支付宝交易提醒",
                content = "你已成功向星巴克付款28.00元",
                timestampMillis = baseTime
            )
        )!!
        val wechatBankSms = engine.parseBankSms(
            RawSmsEvent(
                sender = "95555",
                body = "【招商银行】您尾号1234储蓄卡财付通消费人民币28.00元，余额9,500.00元。",
                timestampMillis = baseTime + 30_000L
            )
        )!!
        val resA = simulateLedger(listOf(alipayNotif, wechatBankSms))
        assertEquals(2, resA.size, "Alipay notif + explicit 财付通(WeChat) Bank SMS must stay 2 distinct records!")

        // Case B: ICBC Push explicitly stating 支付宝 followed 30s later by WeChat notification
        val icbcAlipayPush = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.icbc",
                title = "动账提醒",
                content = "您尾号8899卡快捷支付(支付宝)支出28.00元，余额800.00元。",
                timestampMillis = baseTime
            )
        )!!
        val wechatNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付凭证：向瑞幸咖啡付款￥28.00",
                timestampMillis = baseTime + 30_000L
            )
        )!!
        val resB = simulateLedger(listOf(icbcAlipayPush, wechatNotif))
        assertEquals(2, resB.size, "Explicit Alipay ICBC push + WeChat notif must stay 2 distinct records!")
    }

    @Test
    fun `Meituan plus WeChat bank service notice plus Alipay collapses to 1 Alipay record in every arrival order`() {
        val meituan = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.sankuai.meituan",
                title = "美团外卖",
                content = "您已成功支付36.00元",
                timestampMillis = baseTime
            )
        )!!
        val wechatBankNotice = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "服务通知",
                content = "招商银行储蓄卡(1234)支出36.00元",
                timestampMillis = baseTime + 2_000L
            )
        )!!
        val alipay = engine.parseNotification(
            RawNotificationEvent(
                packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
                title = "支付宝交易提醒",
                content = "你已成功向美团外卖付款36.00元",
                timestampMillis = baseTime + 4_000L
            )
        )!!

        val orders = listOf(
            listOf(meituan, wechatBankNotice, alipay),
            listOf(meituan, alipay, wechatBankNotice),
            listOf(wechatBankNotice, meituan, alipay),
            listOf(wechatBankNotice, alipay, meituan),
            listOf(alipay, meituan, wechatBankNotice),
            listOf(alipay, wechatBankNotice, meituan)
        )
        for ((idx, order) in orders.withIndex()) {
            val res = simulateLedger(order)
            assertEquals(1, res.size, "Order #$idx must collapse to 1 record, got: $res")
            assertEquals(PaymentPlatform.ALIPAY, res.single().platform, "Order #$idx must resolve platform to ALIPAY")
            assertEquals("1234", res.single().cardTail)
        }
    }

    @Test
    fun `WeChat mini-program push plus service notice plus OCR plus bill detail with brand vs legal name collapse to 1 record`() {
        val ocr = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = listOf("支付成功", "肯德基", "¥35.00", "完成"),
                timestampMillis = baseTime
            ),
            captureSource = CaptureSource.OCR
        )!!
        val wechatPayNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付凭证：向百胜餐饮(广东)有限公司付款￥35.00",
                timestampMillis = baseTime + 2_000L
            )
        )!!
        val miniProgramServiceNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "服务通知",
                content = "支付成功通知：向肯德基付款35.00元",
                timestampMillis = baseTime + 5_000L
            )
        )!!
        val billDetailScreen = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.plugin.wallet.ui.WalletOrderInfoNewUI",
                screenTexts = listOf("账单详情", "百胜餐饮(广东)有限公司", "-35.00", "当前状态", "支付成功", "交易单号", "4200002418202611289999999999"),
                timestampMillis = baseTime + 9_000L
            ),
            captureSource = CaptureSource.ACCESSIBILITY
        )!!

        // Test both: starting with notifications only (no OCR first) AND full 4-channel storm
        val notifOnlyRes = simulateLedger(listOf(wechatPayNotif, miniProgramServiceNotif))
        assertEquals(1, notifOnlyRes.size, "微信支付 + 小程序服务通知 with legal vs brand name must merge into 1 record!")

        val fullRes = simulateLedger(listOf(ocr, wechatPayNotif, miniProgramServiceNotif, billDetailScreen))
        assertEquals(1, fullRes.size, "OCR + 微信支付 + 服务通知 + 账单详情 must collapse into 1 record!")
        assertEquals("4200002418202611289999999999", fullRes.single().tradeNo)
    }

    @Test
    fun `WeChat OCR outgoing transfer plus delayed chat bubble return 8s later merge into 1 record`() {
        val ocrTransfer = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = listOf("支付成功", "待孙奇远确认收款", "¥50.00", "完成"),
                timestampMillis = baseTime
            ),
            captureSource = CaptureSource.OCR
        )!!
        val chatTransfer = ParsedTransaction(
            amountCents = 5000L,
            type = TransactionType.EXPENSE,
            platform = PaymentPlatform.WECHAT,
            captureSource = CaptureSource.ACCESSIBILITY,
            merchant = "孙奇远",
            accountHint = "微信零钱",
            occurredAtMillis = baseTime + 8_000L,
            originChannel = OriginChannels.walletChat(AccessibilityScreenParser.PACKAGE_WECHAT)
        )

        val res = simulateLedger(listOf(ocrTransfer, chatTransfer))
        assertEquals(1, res.size, "OCR outgoing transfer + chat bubble 8s later must merge into 1 record!")
    }

    @Test
    fun `same bank app dual push enrichment at 9s and 4min delayed exact card+balance SMS both collapse into 1 record`() {
        val quickPushNoBal = engine.parseNotification(
            RawNotificationEvent(
                packageName = "cmb.pb",
                title = "动账提醒",
                content = "您尾号1234储蓄卡财付通消费人民币42.00元。",
                timestampMillis = baseTime
            )
        )!!
        val enrichedPushSameApp = engine.parseNotification(
            RawNotificationEvent(
                packageName = "cmb.pb",
                title = "动账提醒",
                content = "您尾号1234储蓄卡财付通消费人民币42.00元，余额8,888.00元。",
                timestampMillis = baseTime + 9_000L
            )
        )!!
        val lateCarrierSms = engine.parseBankSms(
            RawSmsEvent(
                sender = "95555",
                body = "【招商银行】您尾号1234储蓄卡财付通消费人民币42.00元，余额8,888.00元。",
                timestampMillis = baseTime + 240_000L // 4 minutes late!
            )
        )!!

        val res = simulateLedger(listOf(quickPushNoBal, enrichedPushSameApp, lateCarrierSms))
        assertEquals(1, res.size, "Dual push enrichment (9s) + 4min delayed exact (cardTail, balance) SMS must collapse to 1 record!")
        assertEquals(888800L, res.single().balanceAfterCents)
    }

    @Test
    fun `tail-less and 尾号-bridged WeChat service bank alerts merge with Alipay in both arrival orders`() {
        val alipay = engine.parseNotification(
            RawNotificationEvent(
                packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
                title = "支付宝交易提醒",
                content = "你已成功向星巴克付款35.00元",
                timestampMillis = baseTime
            )
        )!!

        // Case A: Tail-less WeChat 服务通知 bank card alert ("招商银行信用卡消费35.00元")
        val tailLessAlert = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "服务通知",
                content = "招商银行信用卡消费35.00元",
                timestampMillis = baseTime + 3_000L
            )
        )!!
        for (order in listOf(listOf(alipay, tailLessAlert), listOf(tailLessAlert, alipay))) {
            val res = simulateLedger(order)
            assertEquals(1, res.size, "Tail-less WeChat 服务通知 bank alert + Alipay must merge into 1 record, got: $res")
            assertEquals(PaymentPlatform.ALIPAY, res.single().platform)
            assertEquals("星巴克", res.single().merchant)
            assertEquals("招商银行信用卡", res.single().accountHint)
        }

        // Case B: "尾号" bridge WeChat 服务通知 ("招商银行尾号1234消费35.00元")
        val tailBridgeAlert = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "服务通知",
                content = "招商银行尾号1234消费35.00元",
                timestampMillis = baseTime + 3_000L
            )
        )!!
        for (order in listOf(listOf(alipay, tailBridgeAlert), listOf(tailBridgeAlert, alipay))) {
            val res = simulateLedger(order)
            assertEquals(1, res.size, "尾号-bridged WeChat 服务通知 + Alipay must merge into 1 record, got: $res")
            assertEquals(PaymentPlatform.ALIPAY, res.single().platform)
            assertEquals("星巴克", res.single().merchant)
            assertEquals("1234", res.single().cardTail)
            assertEquals("招商银行(1234)", res.single().accountHint)
        }

        // Case C: Tail-less WeChat 服务通知 with "扣款" ("招商银行信用卡扣款35.00元") arriving BEFORE Alipay
        val debitWordAlert = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "服务通知",
                content = "招商银行信用卡扣款35.00元",
                timestampMillis = baseTime
            )
        )!!
        val resC = simulateLedger(listOf(debitWordAlert, alipay.copy(occurredAtMillis = baseTime + 2_000L)))
        assertEquals(1, resC.size)
        assertEquals("星巴克", resC.single().merchant)
        assertEquals("招商银行信用卡", resC.single().accountHint)

        // Case D: WeChat 服务通知 with bank name + "您在支付宝消费" AND via OEM banner ("应用内通知")
        val spaceWordingAlert = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "服务通知",
                content = "招商银行 您在支付宝消费35.00元",
                timestampMillis = baseTime + 3_000L
            )
        )!!
        for (order in listOf(listOf(alipay, spaceWordingAlert), listOf(spaceWordingAlert, alipay))) {
            val resD = simulateLedger(order)
            assertEquals(1, resD.size, "Space-wording WeChat 服务通知 + Alipay must merge, got: $resD")
            assertEquals(PaymentPlatform.ALIPAY, resD.single().platform)
            assertEquals("招商银行", resD.single().accountHint)
        }

        val oemBannerServiceAlert = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "应用内通知",
                content = "微信 服务通知: 招商银行信用卡消费35.00元",
                timestampMillis = baseTime + 2_000L
            )
        )!!
        assertTrue(oemBannerServiceAlert.originChannel.endsWith(":service_notice"))
        for (order in listOf(listOf(alipay, oemBannerServiceAlert), listOf(oemBannerServiceAlert, alipay))) {
            val resE = simulateLedger(order)
            assertEquals(1, resE.size, "OEM banner WeChat 服务通知 + Alipay must merge into 1 record, got: $resE")
            assertEquals(PaymentPlatform.ALIPAY, resE.single().platform)
            assertEquals("星巴克", resE.single().merchant)
        }

        // Case E: Dated WeChat 服务通知 ("于11月28日12:05消费") arriving BEFORE Alipay must still upgrade merchant to 星巴克
        val datedServiceAlert = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "服务通知",
                content = "招商银行尾号1234于11月28日12:05消费35.00元",
                timestampMillis = baseTime
            )
        )!!
        val resF = simulateLedger(listOf(datedServiceAlert, alipay.copy(occurredAtMillis = baseTime + 2_000L)))
        assertEquals(1, resF.size)
        assertEquals("星巴克", resF.single().merchant)
        assertEquals("1234", resF.single().cardTail)

        // Case F: Merchant with store code (1008店) must NOT get fake cardTail="1008" that blocks Bank SMS card 1234!
        val storeCodeWechat = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付凭证：向瑞幸咖啡(1008店)付款￥18.50",
                timestampMillis = baseTime
            )
        )!!
        val realCardSms = engine.parseBankSms(
            RawSmsEvent(
                sender = "95555",
                body = "【招商银行】您尾号1234储蓄卡财付通消费人民币18.50元，余额9,500.00元。",
                timestampMillis = baseTime + 5_000L
            )
        )!!
        val resStoreCode = simulateLedger(listOf(storeCodeWechat, realCardSms))
        assertEquals(1, resStoreCode.size, "Store code (1008店) must not create fake cardTail blocking Bank SMS merge!")
        assertEquals("1234", resStoreCode.single().cardTail)
    }

    @Test
    fun `PDD notification plus WeChat and MiPay plus UnionPay plus Bank push collapse cleanly to 1 record`() {
        val pddNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.xunmeng.pinduoduo",
                title = "拼多多",
                content = "支付成功：您已成功支付19.90元",
                timestampMillis = baseTime
            )
        )!!
        val wechatNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付凭证：向上海寻梦信息技术有限公司付款￥19.90",
                timestampMillis = baseTime + 3_000L
            )
        )!!
        for (order in listOf(listOf(pddNotif, wechatNotif), listOf(wechatNotif, pddNotif))) {
            val res = simulateLedger(order)
            assertEquals(1, res.size, "PDD notification + WeChat notification must collapse to 1 record")
            assertEquals(PaymentPlatform.WECHAT, res.single().platform)
        }

        // PDD notification with generic status title ("支付成功") arriving BEFORE WeChat must upgrade merchant cleanly
        val pddStatusTitle = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.xunmeng.pinduoduo",
                title = "支付成功",
                content = "您已成功支付19.90元",
                timestampMillis = baseTime
            )
        )!!
        val wechatShop = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付凭证：向瑞幸咖啡付款￥19.90",
                timestampMillis = baseTime + 2_000L
            )
        )!!
        val pddUpgrade = simulateLedger(listOf(pddStatusTitle, wechatShop))
        assertEquals(1, pddUpgrade.size)
        assertEquals("瑞幸咖啡", pddUpgrade.single().merchant)

        // MiPay NFC tap + UnionPay + CMB Push + Bank SMS
        val miPayNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.mipay.wallet",
                title = "小米Pay",
                content = "招商银行尾号1234消费35.00元",
                timestampMillis = baseTime
            )
        )!!
        val unionPayNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.unionpay",
                title = "云闪付",
                content = "您尾号1234卡消费35.00元",
                timestampMillis = baseTime + 2_000L
            )
        )!!
        val cmbPush = engine.parseNotification(
            RawNotificationEvent(
                packageName = "cmb.pb",
                title = "动账提醒",
                content = "您尾号1234储蓄卡消费人民币35.00元，余额9,500.00元。",
                timestampMillis = baseTime + 5_000L
            )
        )!!
        val bankSms = engine.parseBankSms(
            RawSmsEvent(
                sender = "95555",
                body = "【招商银行】您尾号1234储蓄卡消费人民币35.00元，余额9,500.00元。",
                timestampMillis = baseTime + 12_000L
            )
        )!!
        val miPayRes = simulateLedger(listOf(miPayNotif, unionPayNotif, cmbPush, bankSms))
        assertEquals(1, miPayRes.size, "MiPay + UnionPay + CMB Push + Bank SMS must collapse to 1 record!")
        assertEquals("1234", miPayRes.single().cardTail)
        assertEquals(950000L, miPayRes.single().balanceAfterCents)
    }
}
