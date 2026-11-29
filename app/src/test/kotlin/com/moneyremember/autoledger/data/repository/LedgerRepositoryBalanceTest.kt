package com.moneyremember.autoledger.data.repository

import android.app.Application
import androidx.room.Room
import com.moneyremember.autoledger.data.db.AccountEntity
import com.moneyremember.autoledger.data.db.AppDatabase
import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.OriginChannels
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.RawAccessibilityEvent
import com.moneyremember.engine.model.RawNotificationEvent
import com.moneyremember.engine.model.RawSmsEvent
import com.moneyremember.engine.model.TransactionType
import com.moneyremember.engine.parser.AccessibilityScreenParser
import com.moneyremember.engine.parser.BankSmsParser
import com.moneyremember.engine.parser.WeChatNotificationParser
import com.moneyremember.engine.parser.WeChatWalletDetailParser
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class LedgerRepositoryBalanceTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: LedgerRepository

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = LedgerRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun walletWithdrawal_bankSmsThenWeChatNotification_movesBothLegs() = runBlocking {
        val now = System.currentTimeMillis()
        val oldCalibration = now - 60 * 60_000L
        db.accountDao().insertIgnore(
            AccountEntity(
                name = "微信零钱",
                platform = PaymentPlatform.WECHAT.name,
                balanceCents = 50_000L,
                updatedAtMillis = oldCalibration,
                balanceAsOfMillis = oldCalibration
            )
        )

        val bankSms = BankSmsParser.parse(
            RawSmsEvent(
                sender = "95533",
                body = "【建设银行】张三于11月29日10:29向您账户1234支付机构提现存入207.95元,可用余额401.15元。",
                timestampMillis = now
            )
        )!!
        val r1 = repo.persistCapturedTransaction(bankSms, "95533", bankSms.rawSummary)
        assertTrue(r1 is CapturePersistResult.Inserted)

        val cardAcc = checkNotNull(db.accountDao().findByCardTail("1234"))
        assertEquals(40_115L, cardAcc.balanceCents)
        assertEquals(now, cardAcc.balanceAsOfMillis)
        // Wallet side is still unknown after the generic "支付机构" SMS, so WeChat balance hasn't moved yet
        assertEquals(50_000L, checkNotNull(db.accountDao().findByName("微信零钱")).balanceCents)

        val wechatNotif = WeChatNotificationParser.parse(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "零钱提现已到账，提现金额207.95元",
                timestampMillis = now + 5_000L
            )
        )!!
        val r2 = repo.persistCapturedTransaction(wechatNotif, WeChatNotificationParser.PACKAGE_WECHAT, wechatNotif.rawSummary)
        assertTrue("expected Enriched, got $r2", r2 is CapturePersistResult.Enriched)

        val enriched = (r2 as CapturePersistResult.Enriched).entity
        assertEquals(TransactionType.TRANSFER.name, enriched.type)
        assertEquals("微信零钱", enriched.transferFromAccount)
        assertEquals(cardAcc.name, enriched.transferToAccount)

        // WeChat wallet deducted 207.95 -> 292.05; bank card stays at exact 401.15
        assertEquals(50_000L - 20_795L, checkNotNull(db.accountDao().findByName("微信零钱")).balanceCents)
        assertEquals(40_115L, checkNotNull(db.accountDao().findByCardTail("1234")).balanceCents)
    }

    @Test
    fun staleHistoryViewAndOlderBalanceSnapshot_neverMoveCurrentBalance() = runBlocking {
        val now = System.currentTimeMillis()
        db.accountDao().insertIgnore(
            AccountEntity(
                name = "微信零钱",
                platform = PaymentPlatform.WECHAT.name,
                balanceCents = 50_000L,
                updatedAtMillis = now,
                balanceAsOfMillis = now
            )
        )

        // Viewing an old refund detail page from 3 hours ago via OCR must record the row without changing balance
        val oldRefund = ParsedTransaction(
            amountCents = 8_800L,
            type = TransactionType.REFUND,
            platform = PaymentPlatform.WECHAT,
            captureSource = CaptureSource.OCR,
            merchant = "旧转账退还",
            accountHint = "微信零钱",
            occurredAtMillis = now - 3 * 3_600_000L,
            originChannel = OriginChannels.walletOcr(AccessibilityScreenParser.PACKAGE_WECHAT)
        )
        repo.persistCapturedTransaction(oldRefund, AccessibilityScreenParser.PACKAGE_WECHAT, "old refund")
        assertEquals(50_000L, checkNotNull(db.accountDao().findByName("微信零钱")).balanceCents)

        // A delayed SMS carrying an older balance snapshot must not overwrite a newer snapshot
        val cardNow = now
        db.accountDao().insertIgnore(
            AccountEntity(
                name = "招商银行(1234)",
                platform = PaymentPlatform.BANK_CARD.name,
                balanceCents = 100_000L,
                cardTail = "1234",
                updatedAtMillis = cardNow,
                balanceAsOfMillis = cardNow
            )
        )
        val olderSms = ParsedTransaction(
            amountCents = 2_000L,
            type = TransactionType.EXPENSE,
            platform = PaymentPlatform.BANK_CARD,
            captureSource = CaptureSource.BANK_SMS,
            merchant = "旧消费",
            accountHint = "招商银行(1234)",
            cardTail = "1234",
            balanceAfterCents = 102_000L,
            occurredAtMillis = cardNow - 60_000L,
            originChannel = OriginChannels.BANK_SMS
        )
        repo.persistCapturedTransaction(olderSms, "95555", "old sms")
        assertEquals(100_000L, checkNotNull(db.accountDao().findByCardTail("1234")).balanceCents)
    }

    @Test
    fun walletDetailScrollToOlderPage_backfillsRowsWithoutRollingBackBalance() = runBlocking {
        val now = System.currentTimeMillis()
        val recentBatch = WeChatWalletDetailParser.parse(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.framework.app.UIPageFragmentActivity",
                screenTexts = listOf("零钱明细", "扫二维码付款-给便利店", "今天 10:00", "-12.50", "余额 500.00"),
                timestampMillis = now
            )
        )!!
        repo.syncWeChatWalletDetailBatch(recentBatch)
        assertEquals(50_000L, checkNotNull(db.accountDao().findByName("微信零钱")).balanceCents)

        val olderBatch = WeChatWalletDetailParser.parse(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.framework.app.UIPageFragmentActivity",
                screenTexts = listOf("零钱明细", "扫二维码付款-给早点铺", "昨天 08:00", "-8.00", "余额 620.00"),
                timestampMillis = now
            )
        )!!
        repo.syncWeChatWalletDetailBatch(olderBatch)

        // Both rows exist in DB, yet balance remains at the newer 500.00 snapshot
        assertEquals(2, db.transactionDao().getAllOnce().size)
        assertEquals(50_000L, checkNotNull(db.accountDao().findByName("微信零钱")).balanceCents)
    }

    @Test
    fun crossPlatformMerge_wechatThenBankSms_reversesWalletDeltaAndCalibratesCard() = runBlocking {
        val now = System.currentTimeMillis()
        val oldCalibration = now - 60 * 60_000L
        db.accountDao().insertIgnore(
            AccountEntity(
                name = "微信零钱",
                platform = PaymentPlatform.WECHAT.name,
                balanceCents = 50_000L,
                updatedAtMillis = oldCalibration,
                balanceAsOfMillis = oldCalibration
            )
        )

        val wechatExpense = ParsedTransaction(
            amountCents = 4_280L,
            type = TransactionType.EXPENSE,
            platform = PaymentPlatform.WECHAT,
            captureSource = CaptureSource.NOTIFICATION,
            merchant = "瑞幸咖啡",
            accountHint = "微信零钱",
            occurredAtMillis = now,
            originChannel = OriginChannels.walletNotif(AccessibilityScreenParser.PACKAGE_WECHAT, "wechat_pay")
        )
        repo.persistCapturedTransaction(wechatExpense, AccessibilityScreenParser.PACKAGE_WECHAT, "wechat pay")
        assertEquals(50_000L - 4_280L, checkNotNull(db.accountDao().findByName("微信零钱")).balanceCents)

        val bankSms = BankSmsParser.parse(
            RawSmsEvent(
                sender = "95555",
                body = "【招商银行】您账户1234于11月27日12:05通过财付通快捷支付人民币42.80元，当前余额5,600.20元。",
                timestampMillis = now + 3_000L
            )
        )!!
        val merged = repo.persistCapturedTransaction(bankSms, "95555", bankSms.rawSummary)
        assertTrue("expected Enriched, got $merged", merged is CapturePersistResult.Enriched)

        // Wallet delta was rolled back; bank card was set to exact 5,600.20
        assertEquals(50_000L, checkNotNull(db.accountDao().findByName("微信零钱")).balanceCents)
        assertEquals(560_020L, checkNotNull(db.accountDao().findByCardTail("1234")).balanceCents)
    }

    @Test
    fun deleteTransaction_reversesLiveDeltaAndLeavesPreSnapshotHistoryUntouched() = runBlocking {
        val now = System.currentTimeMillis()
        val calibration = now - 10 * 60_000L
        db.accountDao().insertIgnore(
            AccountEntity(
                name = "微信零钱",
                platform = PaymentPlatform.WECHAT.name,
                balanceCents = 50_000L,
                updatedAtMillis = calibration,
                balanceAsOfMillis = calibration
            )
        )

        val liveId = repo.addManualTransaction(
            amountCents = 1_500L,
            type = TransactionType.EXPENSE,
            merchant = "午饭",
            category = "餐饮美食",
            accountName = "微信零钱",
            note = "",
            occurredAtMillis = now
        )
        assertEquals(48_500L, checkNotNull(db.accountDao().findByName("微信零钱")).balanceCents)

        // Manual backfill of a transaction that occurred BEFORE calibration does not touch balance
        val oldId = repo.addManualTransaction(
            amountCents = 3_000L,
            type = TransactionType.EXPENSE,
            merchant = "昨天晚餐",
            category = "餐饮美食",
            accountName = "微信零钱",
            note = "",
            occurredAtMillis = calibration - 60_000L
        )
        assertEquals(48_500L, checkNotNull(db.accountDao().findByName("微信零钱")).balanceCents)

        // Deleting old backfill leaves balance untouched; deleting live transaction restores 15.00
        repo.deleteTransaction(oldId)
        assertEquals(48_500L, checkNotNull(db.accountDao().findByName("微信零钱")).balanceCents)

        repo.deleteTransaction(liveId)
        assertEquals(50_000L, checkNotNull(db.accountDao().findByName("微信零钱")).balanceCents)
    }

    @Test
    fun batchZeroAndDeleteAccounts_updatesOnlySelectedAndPreservesTransactions() = runBlocking {
        repo.addAccount("微信零钱", PaymentPlatform.WECHAT, 50_000L, isCredit = false)
        repo.addAccount("支付宝余额", PaymentPlatform.ALIPAY, 30_000L, isCredit = false)
        repo.addAccount("招行信用卡", PaymentPlatform.BANK_CARD, -12_000L, isCredit = true)

        val wx = checkNotNull(db.accountDao().findByName("微信零钱"))
        val ali = checkNotNull(db.accountDao().findByName("支付宝余额"))
        val card = checkNotNull(db.accountDao().findByName("招行信用卡"))

        val txId = repo.addManualTransaction(
            amountCents = 1_000L,
            type = TransactionType.EXPENSE,
            merchant = "早餐",
            category = "餐饮美食",
            accountName = "微信零钱",
            note = ""
        )

        // Batch zero resets selected accounts to 0 and advances balanceAsOfMillis, leaving unselected intact
        val zeroed = repo.zeroAccountBalancesBatch(setOf(wx.id, card.id))
        assertEquals(2, zeroed)
        val wxAfterZero = checkNotNull(db.accountDao().findByName("微信零钱"))
        val cardAfterZero = checkNotNull(db.accountDao().findByName("招行信用卡"))
        val aliAfterZero = checkNotNull(db.accountDao().findByName("支付宝余额"))
        assertEquals(0L, wxAfterZero.balanceCents)
        assertTrue(wxAfterZero.balanceAsOfMillis > 0L)
        assertEquals(0L, cardAfterZero.balanceCents)
        assertEquals(30_000L, aliAfterZero.balanceCents)

        // Batch delete removes selected accounts without touching existing transactions
        val deleted = repo.deleteAccountsBatch(setOf(wx.id, card.id))
        assertEquals(2, deleted)
        assertEquals(listOf("支付宝余额"), db.accountDao().getAllOnce().map { it.name })
        assertEquals(txId, checkNotNull(db.transactionDao().getById(txId)).id)
    }
}
