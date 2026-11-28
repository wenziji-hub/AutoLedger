package com.moneyremember.engine

import com.moneyremember.engine.dedup.LiveCaptureSuppressionTracker
import com.moneyremember.engine.dedup.ScreenCaptureSessionGuard
import com.moneyremember.engine.importer.BillCsvImporter
import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.ExistingRecordSnapshot
import com.moneyremember.engine.model.OriginChannels
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.RawAccessibilityEvent
import com.moneyremember.engine.model.RawNotificationEvent
import com.moneyremember.engine.model.RawSmsEvent
import com.moneyremember.engine.model.TransactionType
import com.moneyremember.engine.overlay.OverlayDisplaySnapshot
import com.moneyremember.engine.overlay.OverlayUpdateReducer
import com.moneyremember.engine.overlay.OverlayUserEdits
import com.moneyremember.engine.parser.AccessibilityScreenParser
import com.moneyremember.engine.parser.AlipayNotificationParser
import com.moneyremember.engine.parser.WeChatNotificationParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDateTime
import java.time.ZoneId

class MultiPlatformProtectionTest {

    private val engine = CaptureEngine()
    private val zone = ZoneId.of("Asia/Shanghai")
    private val baseTime = LocalDateTime.of(2026, 11, 28, 18, 10, 0).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `LiveCaptureSuppressionTracker blocks trailing bank SMS and UnionPay after undo yet allows genuine later same-channel payment`() {
        val tracker = LiveCaptureSuppressionTracker()

        val ocrTx = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = listOf("支付成功", "瑞幸咖啡", "¥18.50", "完成"),
                timestampMillis = baseTime
            ),
            captureSource = CaptureSource.OCR
        )!!

        // User taps 「撤销误记」 1 second after capture
        tracker.recordUndone(
            amountCents = ocrTx.amountCents,
            type = ocrTx.type,
            platform = ocrTx.platform,
            cardTail = ocrTx.cardTail,
            balanceAfterCents = ocrTx.balanceAfterCents,
            tradeNo = ocrTx.tradeNo,
            originChannels = setOf(ocrTx.originChannel),
            occurredAtMillis = ocrTx.occurredAtMillis,
            undoneAtMillis = baseTime + 1_000L
        )

        // 3s later: trailing WeChat notification, UnionPay push, and Bank SMS arrive -> ALL suppressed!
        val trailingWechat = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付凭证：向瑞幸咖啡付款￥18.50",
                timestampMillis = baseTime + 3_000L
            )
        )!!
        val trailingUnionpay = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.unionpay",
                title = "云闪付",
                content = "您尾号1234卡消费18.50元",
                timestampMillis = baseTime + 4_000L
            )
        )!!
        val trailingBankSms = engine.parseBankSms(
            RawSmsEvent(
                sender = "95555",
                body = "【招商银行】您尾号1234储蓄卡财付通消费人民币18.50元，余额9,500.00元。",
                timestampMillis = baseTime + 15_000L
            )
        )!!
        assertTrue(tracker.shouldSuppress(trailingWechat, baseTime + 3_000L))
        assertTrue(tracker.shouldSuppress(trailingUnionpay, baseTime + 4_000L))
        assertTrue(tracker.shouldSuppress(trailingBankSms, baseTime + 15_000L))

        // Unrelated explicit Alipay payment of same amount is NOT suppressed!
        val unrelatedAlipay = engine.parseNotification(
            RawNotificationEvent(
                packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
                title = "支付宝交易提醒",
                content = "你已成功向星巴克付款18.50元",
                timestampMillis = baseTime + 10_000L
            )
        )!!
        assertFalse(tracker.shouldSuppress(unrelatedAlipay, baseTime + 10_000L))

        // Genuine new payment on SAME channel (wallet_ocr) 60s later is NOT suppressed!
        val laterNewOcr = ocrTx.copy(occurredAtMillis = baseTime + 60_000L)
        assertFalse(tracker.shouldSuppress(laterNewOcr, baseTime + 60_000L))
    }

    @Test
    fun `ScreenCaptureSessionGuard latches unchanged pay-success screen past overlay timeout, resets on window or password sheet, excludes CollectMainUI`() {
        val guard = ScreenCaptureSessionGuard()
        val pkg = AccessibilityScreenParser.PACKAGE_WECHAT
        val payActivity = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity"

        val tx = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = pkg,
                className = payActivity,
                screenTexts = listOf("支付成功", "瑞幸咖啡", "¥18.50", "完成"),
                timestampMillis = baseTime
            ),
            captureSource = CaptureSource.OCR
        )!!

        guard.onWindowChanged(pkg, payActivity)
        assertFalse(guard.shouldSuppressDuplicateInSameWindow(pkg, payActivity, tx, baseTime))
        guard.recordCaptured(pkg, payActivity, tx, baseTime)

        // 8 seconds later (after 5s overlay auto-dismisses!), staying on SAME 支付成功 screen -> SUPPRESSED!
        val rescanAt8s = tx.copy(occurredAtMillis = baseTime + 8_000L)
        assertTrue(guard.shouldSuppressDuplicateInSameWindow(pkg, payActivity, rescanAt8s, baseTime + 8_000L))

        // In-place password sheet appears on same Activity -> resets latch so next payment captures!
        guard.onPrePaymentSheetObserved()
        val nextPay = tx.copy(occurredAtMillis = baseTime + 15_000L)
        assertFalse(guard.shouldSuppressDuplicateInSameWindow(pkg, payActivity, nextPay, baseTime + 15_000L))
        guard.recordCaptured(pkg, payActivity, nextPay, baseTime + 15_000L)

        // Switching Activity and coming back -> resets latch!
        guard.onWindowChanged(pkg, "com.tencent.mm.ui.LauncherUI")
        guard.onWindowChanged(pkg, payActivity)
        assertFalse(guard.shouldSuppressDuplicateInSameWindow(pkg, payActivity, nextPay, baseTime + 20_000L))

        // CollectMainUI (二维码收款) is NEVER latched so shopkeepers capture back-to-back identical QR payments!
        val collectActivity = "com.tencent.mm.plugin.collect.ui.CollectMainUI"
        val qrReceipt = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = pkg,
                className = collectActivity,
                screenTexts = listOf("二维码收款", "扫一扫向我付钱", "张三", "￥10.00", "已收款"),
                timestampMillis = baseTime + 30_000L
            )
        )!!
        guard.onWindowChanged(pkg, collectActivity)
        guard.recordCaptured(pkg, collectActivity, qrReceipt, baseTime + 30_000L)
        assertFalse(guard.shouldSuppressDuplicateInSameWindow(pkg, collectActivity, qrReceipt, baseTime + 40_000L))
    }

    @Test
    fun `parseAlipayScreen extracts embedded bill timestamp and rejects historical bill detail older than 30 min`() {
        val nowMillis = LocalDateTime.of(2026, 11, 28, 18, 30, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

        // 1. Recent Alipay bill detail (5 minutes ago) -> parses with exact embedded timestamp (18:25:00)!
        val recentBill = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_ALIPAY,
                screenTexts = listOf(
                    "账单详情",
                    "星巴克",
                    "-36.00",
                    "交易成功",
                    "付款方式",
                    "花呗",
                    "创建时间",
                    "2026-11-28 18:25:00",
                    "订单号",
                    "2026112822001400000000000099"
                ),
                timestampMillis = nowMillis
            )
        )
        assertNotNull(recentBill)
        val expectedTs = LocalDateTime.of(2026, 11, 28, 18, 25, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        assertEquals(expectedTs, recentBill!!.occurredAtMillis)
        assertEquals("2026112822001400000000000099", recentBill.tradeNo)

        // 2. Old Alipay bill detail from yesterday -> MUST return null!
        val oldBill = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_ALIPAY,
                screenTexts = listOf(
                    "账单详情",
                    "星巴克",
                    "-36.00",
                    "交易成功",
                    "创建时间",
                    "2026-11-27 12:00:00",
                    "订单号",
                    "2026112722001400000000000088"
                ),
                timestampMillis = nowMillis
            )
        )
        assertNull(oldBill, "Opening an old Alipay bill detail (>30min old) must NOT re-record a duplicate!")
    }

    @Test
    fun `merchant logistics notifications are ignored and multi-line SMS and Alipay notifications resist noise poisoning`() {
        // 1. Meituan & JD order logistics / delivery notifications mentioning "支付" must return null!
        val meituanAccepted = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.sankuai.meituan",
                title = "美团外卖",
                content = "商家已接单：您支付的35.00元外卖预计30分钟送达",
                timestampMillis = baseTime
            )
        )
        assertNull(meituanAccepted, "Meituan order-accepted logistics notice must NOT create duplicate expense!")

        val jdShipped = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.jingdong.app.mall",
                title = "京东物流",
                content = "您支付的88.00元订单已出库，正在配送中",
                timestampMillis = baseTime
            )
        )
        assertNull(jdShipped, "JD shipping notice must NOT create duplicate expense!")

        // 2. Multi-line SMS app notification with old OTP + new bank debit parses the debit cleanly!
        val multiLineSms = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.xiaomi.mms",
                title = "95555",
                content = "【招商银行】您的验证码为123456，5分钟内有效。\n【招商银行】您尾号1234储蓄卡财付通消费人民币35.00元，余额9,500.00元。",
                timestampMillis = baseTime
            )
        )
        assertNotNull(multiLineSms, "Old OTP line must not poison a new bank SMS line in the same notification!")
        assertEquals(3500L, multiLineSms!!.amountCents)
        assertEquals("1234", multiLineSms.cardTail)

        // 3. Multi-line Alipay notification with old Ant Forest line + new payment parses cleanly!
        val multiLineAlipay = engine.parseNotification(
            RawNotificationEvent(
                packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
                title = "支付宝",
                content = "蚂蚁森林：好友偷取了你的能量\n你已成功向盒马鲜生付款28.00元",
                timestampMillis = baseTime
            )
        )
        assertNotNull(multiLineAlipay, "Older Ant Forest line must not poison a new Alipay payment line!")
        assertEquals(2800L, multiLineAlipay!!.amountCents)
        assertEquals("盒马鲜生", multiLineAlipay.merchant)

        // 4. WeChat personal chat routed via Accessibility fallback ("应用内通知") must still be rejected!
        val friendChatFallback = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "应用内通知",
                content = "小明: 我今天收款了50.00元",
                timestampMillis = baseTime
            )
        )
        assertNull(friendChatFallback, "Personal chat routed via 应用内通知 fallback must NOT be parsed as payment!")
    }

    @Test
    fun `BillCsvImporter reconcile updates working snapshots so two distinct same-amount CSV rows do not collide on one existing record`() {
        val csv = """
            微信支付账单明细,,,,,,,,
            交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注
            2026-11-28 18:10:00,商户消费,深圳地铁,乘车码,支出,¥2.00,零钱,支付成功,4200002418000000000000000011,M11,/
            2026-11-28 18:11:00,商户消费,深圳地铁,乘车码,支出,¥2.00,零钱,支付成功,4200002418000000000000000012,M12,/
        """.trimIndent()
        val parsed = BillCsvImporter.parseCsv(csv, zoneId = zone)
        assertEquals(2, parsed.parsedTransactions.size)

        val existing = ExistingRecordSnapshot(
            id = 55L,
            amountCents = 200L,
            type = TransactionType.EXPENSE,
            platform = PaymentPlatform.WECHAT,
            merchant = "深圳地铁",
            accountHint = "微信零钱",
            tradeNo = null,
            occurredAtMillis = baseTime,
            sources = setOf(CaptureSource.NOTIFICATION),
            originChannels = setOf(OriginChannels.walletNotif(WeChatNotificationParser.PACKAGE_WECHAT, "wechat_pay"))
        )

        val report = BillCsvImporter.reconcile(parsed, listOf(existing))
        assertEquals(1, report.toMerge.size, "Row 1 should merge and enrich tradeNo on existing row 55")
        assertEquals(1, report.toInsert.size, "Row 2 with distinct tradeNo must insert as a new record, NOT re-merge into row 55!")
        assertEquals("4200002418000000000000000011", report.toMerge.single().mergedTradeNo)
        assertEquals("4200002418000000000000000012", report.toInsert.single().tradeNo)
    }

    @Test
    fun `OverlayUpdateReducer computes minimal in-place view updates and preserves user edits on the overlay`() {
        val initial = OverlayDisplaySnapshot(
            id = 42L,
            amountCents = 3500L,
            type = TransactionType.EXPENSE,
            platform = PaymentPlatform.MEITUAN,
            sources = setOf(CaptureSource.NOTIFICATION),
            merchant = "美团消费",
            accountName = "美团",
            category = "餐饮美食"
        )

        // 1. Trailing WeChat + Bank enrichment with NO user edits: updates badge, merchant, account in-place
        //    without rebuilding category chips when category & type stayed identical!
        val enriched = initial.copy(
            platform = PaymentPlatform.WECHAT,
            sources = setOf(CaptureSource.NOTIFICATION, CaptureSource.BANK_SMS),
            merchant = "肯德基",
            accountName = "招商银行储蓄卡(1234)"
        )
        val planNoEdit = OverlayUpdateReducer.computeInPlaceUpdate(initial, enriched, OverlayUserEdits())
        assertNotNull(planNoEdit)
        assertTrue(planNoEdit!!.updateBadge)
        assertTrue(planNoEdit.updateMerchant)
        assertTrue(planNoEdit.updateAccount)
        assertFalse(planNoEdit.updateTypeAndAmount)
        assertFalse(planNoEdit.updateCategorySelection)
        assertFalse(planNoEdit.rebuildCategoryChips, "Category chips must not rebuild when category & type did not change")
        assertFalse(planNoEdit.persistUserTypeBack)
        assertFalse(planNoEdit.persistUserAccountBack)
        assertFalse(planNoEdit.persistUserCategoryBack)
        assertEquals("肯德基", planNoEdit.resolved.merchant)
        assertEquals("招商银行储蓄卡(1234)", planNoEdit.resolved.accountName)

        // 1b. Same-type category upgrade ("其他消费" -> "餐饮美食") updates selection in-place WITHOUT tearing down chips!
        val catUpgraded = initial.copy(merchant = "瑞幸咖啡", category = "餐饮美食")
        val planCatOnly = OverlayUpdateReducer.computeInPlaceUpdate(
            current = initial.copy(category = "其他消费"),
            incoming = catUpgraded,
            userEdits = OverlayUserEdits()
        )
        assertNotNull(planCatOnly)
        assertTrue(planCatOnly!!.updateCategorySelection)
        assertFalse(planCatOnly.rebuildCategoryChips, "Same-type category upgrade must update chip selection in-place without rebuilding views")

        // 1c. Type upgrade (INCOME -> TRANSFER on withdrawal merge) triggers full chip rebuild for new type's categories
        val typeUpgraded = initial.copy(type = TransactionType.TRANSFER, category = "内部转账")
        val planTypeChange = OverlayUpdateReducer.computeInPlaceUpdate(
            current = initial.copy(type = TransactionType.INCOME, category = "收款转账"),
            incoming = typeUpgraded,
            userEdits = OverlayUserEdits()
        )
        assertNotNull(planTypeChange)
        assertTrue(planTypeChange!!.updateTypeAndAmount)
        assertTrue(planTypeChange.rebuildCategoryChips)
        assertFalse(planTypeChange.updateCategorySelection)

        // 2. User already edited category, account, and type on the overlay -> background merge updates
        //    merchant & badge ONLY, preserves every user-edited field, and flags DB persist-back!
        val userEditedCurrent = initial.copy(
            type = TransactionType.TRANSFER,
            accountName = "支付宝花呗",
            category = "内部转账"
        )
        val edits = OverlayUserEdits(editedType = true, editedAccount = true, editedCategory = true)
        val planRespectEdits = OverlayUpdateReducer.computeInPlaceUpdate(userEditedCurrent, enriched, edits)
        assertNotNull(planRespectEdits)
        assertTrue(planRespectEdits!!.updateBadge)
        assertTrue(planRespectEdits.updateMerchant)
        assertFalse(planRespectEdits.updateAccount, "User-edited account must NOT be overwritten by background merge!")
        assertFalse(planRespectEdits.updateTypeAndAmount, "User-edited type must NOT be overwritten by background merge!")
        assertFalse(planRespectEdits.rebuildCategoryChips, "User-edited category must NOT be overwritten by background merge!")
        assertEquals("肯德基", planRespectEdits.resolved.merchant)
        assertEquals(TransactionType.TRANSFER, planRespectEdits.resolved.type)
        assertEquals("支付宝花呗", planRespectEdits.resolved.accountName)
        assertEquals("内部转账", planRespectEdits.resolved.category)
        assertTrue(planRespectEdits.persistUserTypeBack)
        assertTrue(planRespectEdits.persistUserAccountBack)
        assertTrue(planRespectEdits.persistUserCategoryBack)

        // 3. Mismatched transaction id returns null (never cross-contaminates another overlay)
        assertNull(OverlayUpdateReducer.computeInPlaceUpdate(initial, enriched.copy(id = 99L), OverlayUserEdits()))

        // 4. Metadata-only enrichment (same visual fields) reports hasAnyVisualChange == false
        val metadataOnly = OverlayUpdateReducer.computeInPlaceUpdate(initial, initial.copy(), OverlayUserEdits())
        assertNotNull(metadataOnly)
        assertFalse(metadataOnly!!.hasAnyVisualChange)
    }
}
