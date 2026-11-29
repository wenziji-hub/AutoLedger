package com.moneyremember.autoledger.data.db

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.OriginChannels
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.TransactionType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Upgrade-path regression tests for [AppDatabase.MIGRATION_1_2] (v1.6.1 / Build 33 -> v1.7.0 / Build 34).
 *
 * The fixture is a v1 database built from Room's own generated v2 DDL minus `transactions.originChannels`, which
 * `git diff 043702c e2dfe0a` shows is the only schema change between the two releases. It is opened through the
 * production [AppDatabase.buildDatabase], so these tests also fail if the migration is ever unregistered. While
 * opening, Room runs the migration, validates every table against the v2 entities (throwing "Migration didn't
 * properly handle ..." on any drift) and only then stamps the v2 identity hash.
 *
 * Runs on the JVM against Robolectric's native SQLite: `gradle :app:testDebugUnitTest`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AppDatabaseMigrationTest {

    private lateinit var app: Application
    private lateinit var dbFile: File

    @Before
    fun createV1Database() {
        app = RuntimeEnvironment.getApplication()
        dbFile = app.getDatabasePath(LEGACY_DB_FILE_NAME)
        dbFile.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
            V1_SCHEMA.forEach { db.execSQL(it) }
            V1_TRANSACTIONS.forEach { db.insertRow("transactions", it.toV1Row()) }
            V1_ACCOUNTS.forEach { db.insertRow("accounts", it.toRow()) }
            V1_RULES.forEach { db.insertRow("category_rules", it.toRow()) }
            V1_LOGS.forEach { db.insertRow("raw_capture_logs", it.toRow()) }
            // Captured, then deleted by the user before upgrading: sqlite_sequence keeps its id while a log still links to it
            db.insertRow("transactions", DELETED_V1_TRANSACTION.toV1Row())
            db.execSQL("DELETE FROM `transactions` WHERE `id` = ?", arrayOf<Any>(DELETED_TX_ID))
            db.version = 1
        }
    }

    @Test
    fun migrate1To3_keepsEveryTransactionBalanceRuleAndLog() = runBlocking<Unit> {
        val db = AppDatabase.buildDatabase(app)
        try {
            // Every v1 field survives untouched and the new columns back-fill with defaults
            assertEquals(V1_TRANSACTIONS, db.transactionDao().getAllOnce().sortedBy { it.id })
            // Exactly the user's accounts and balances: an upgrade must never re-run onCreate's default-account seeding
            assertEquals(V1_ACCOUNTS, db.accountDao().getAllOnce())
            assertEquals(V1_RULES, db.categoryRuleDao().getAllOnce().sortedBy { it.id })
            assertEquals(V1_LOGS, db.rawCaptureLogDao().observeRecent().first().sortedBy { it.id })
        } finally {
            db.close()
        }

        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            assertEquals(3, raw.version)
            val txCols = mutableMapOf<String, Pair<Int, String?>>()
            raw.rawQuery("PRAGMA table_info(transactions)", null).use { c ->
                while (c.moveToNext()) {
                    txCols[c.getString(c.getColumnIndexOrThrow("name"))] =
                        c.getInt(c.getColumnIndexOrThrow("notnull")) to c.getString(c.getColumnIndexOrThrow("dflt_value"))
                }
            }
            assertEquals(1 to "''", txCols["originChannels"])
            assertEquals(1 to "''", txCols["transferFromAccount"])
            assertEquals(1 to "''", txCols["transferToAccount"])

            var balanceAsOf: Pair<Int, String?>? = null
            raw.rawQuery("PRAGMA table_info(accounts)", null).use { c ->
                while (c.moveToNext()) {
                    if (c.getString(c.getColumnIndexOrThrow("name")) == "balanceAsOfMillis") {
                        balanceAsOf = c.getInt(c.getColumnIndexOrThrow("notnull")) to
                            c.getString(c.getColumnIndexOrThrow("dflt_value"))
                    }
                }
            }
            assertEquals(1 to "0", balanceAsOf)
        }
    }

    @Test
    fun migrate2To3_preservesOriginChannelsAndAddsTransferLegsAndBalanceAsOf() = runBlocking<Unit> {
        // Overwrite fixture with a genuine v2 database (v1.7.0 / v1.7.1)
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            raw.execSQL("ALTER TABLE transactions ADD COLUMN originChannels TEXT NOT NULL DEFAULT ''")
            raw.execSQL(
                "UPDATE transactions SET originChannels = ? WHERE id = 1",
                arrayOf<Any>(OriginChannels.walletNotif(WECHAT_PKG))
            )
            raw.version = 2
        }

        val db = AppDatabase.buildDatabase(app)
        try {
            val tx1 = checkNotNull(db.transactionDao().getById(1L))
            assertEquals(OriginChannels.walletNotif(WECHAT_PKG), tx1.originChannels)
            assertEquals("", tx1.transferFromAccount)
            assertEquals("", tx1.transferToAccount)
            assertEquals(0L, checkNotNull(db.accountDao().findByName("微信零钱")).balanceAsOfMillis)
        } finally {
            db.close()
        }
    }

    @Test
    fun migratedRows_acceptOriginChannelsTransferLegsAndDeletedIdsAreNeverReused() = runBlocking<Unit> {
        val db = AppDatabase.buildDatabase(app)
        try {
            val dao = db.transactionDao()

            // A trailing platform merging into a pre-upgrade transaction records its channels & legs on the migrated row
            val channels = setOf(OriginChannels.walletNotif(WECHAT_PKG), OriginChannels.BANK_SMS)
            val enriched = checkNotNull(dao.getById(1L)).copy(
                originChannels = channels.joinToString(","),
                transferFromAccount = "微信零钱",
                transferToAccount = "银行储蓄卡"
            )
            dao.update(enriched)
            assertEquals(enriched, dao.getById(1L))
            assertEquals(channels, dao.getById(1L)?.originChannelSet())

            // Account balanceAsOfMillis updates cleanly via setBalance
            val acc = checkNotNull(db.accountDao().findByName("微信零钱"))
            db.accountDao().setBalance(acc.id, 99_900L, asOfMillis = T0 + 10 * MINUTE, now = T0 + 10 * MINUTE)
            val updatedAcc = checkNotNull(db.accountDao().findByName("微信零钱"))
            assertEquals(99_900L, updatedAcc.balanceCents)
            assertEquals(T0 + 10 * MINUTE, updatedAcc.balanceAsOfMillis)

            // The in-place ALTER TABLE keeps AUTOINCREMENT state, so the id of the capture deleted before the upgrade
            // (still referenced by raw_capture_logs.linkedTransactionId) is never handed to a new transaction
            val newId = dao.insert(POST_UPGRADE_TRANSACTION)
            assertEquals(DELETED_TX_ID + 1, newId)
            assertEquals(POST_UPGRADE_TRANSACTION.copy(id = newId), dao.getById(newId))
        } finally {
            db.close()
        }
    }

    private companion object {
        /** File name every v1.6.1 install already has on disk; changing it would silently orphan the user's ledger. */
        const val LEGACY_DB_FILE_NAME = "auto_ledger.db"
        const val WECHAT_PKG = "com.tencent.mm"
        const val ALIPAY_PKG = "com.eg.android.AlipayGphone"
        const val DELETED_TX_ID = 7L

        /** 2026-11-27 12:00:00 +08:00 */
        const val T0 = 1_795_752_000_000L
        const val MINUTE = 60_000L

        /** Room-generated v2 DDL (AppDatabase_Impl) minus `originChannels`, i.e. exactly what v1.6.1 created. */
        val V1_SCHEMA = listOf(
            "CREATE TABLE IF NOT EXISTS `transactions` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `amountCents` INTEGER NOT NULL, `type` TEXT NOT NULL, `platform` TEXT NOT NULL, `captureSources` TEXT NOT NULL, `merchant` TEXT NOT NULL, `category` TEXT NOT NULL, `accountName` TEXT NOT NULL, `note` TEXT NOT NULL, `tradeNo` TEXT, `cardTail` TEXT, `balanceAfterCents` INTEGER, `occurredAtMillis` INTEGER NOT NULL, `createdAtMillis` INTEGER NOT NULL, `confirmedByUser` INTEGER NOT NULL, `rawSummary` TEXT NOT NULL)",
            "CREATE INDEX IF NOT EXISTS `index_transactions_occurredAtMillis` ON `transactions` (`occurredAtMillis`)",
            "CREATE INDEX IF NOT EXISTS `index_transactions_tradeNo` ON `transactions` (`tradeNo`)",
            "CREATE INDEX IF NOT EXISTS `index_transactions_type_occurredAtMillis` ON `transactions` (`type`, `occurredAtMillis`)",
            "CREATE TABLE IF NOT EXISTS `accounts` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `platform` TEXT NOT NULL, `balanceCents` INTEGER NOT NULL, `cardTail` TEXT, `isCredit` INTEGER NOT NULL, `updatedAtMillis` INTEGER NOT NULL)",
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_accounts_name` ON `accounts` (`name`)",
            "CREATE TABLE IF NOT EXISTS `category_rules` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `keyword` TEXT NOT NULL, `category` TEXT NOT NULL, `transactionType` TEXT, `priority` INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS `raw_capture_logs` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `source` TEXT NOT NULL, `packageOrSender` TEXT NOT NULL, `rawText` TEXT NOT NULL, `outcome` TEXT NOT NULL, `detail` TEXT NOT NULL, `linkedTransactionId` INTEGER, `createdAtMillis` INTEGER NOT NULL)",
            "CREATE INDEX IF NOT EXISTS `index_raw_capture_logs_createdAtMillis` ON `raw_capture_logs` (`createdAtMillis`)",
            "CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)",
            // Room re-stamps this with the v2 hash only after the migrated schema validates, so the v1 value is irrelevant
            "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, 'v1.6.1-identity-hash')"
        )

        val V1_TRANSACTIONS = listOf(
            TransactionEntity(
                id = 1L,
                amountCents = 3_200L,
                type = TransactionType.EXPENSE.name,
                platform = PaymentPlatform.WECHAT.name,
                captureSources = "${CaptureSource.NOTIFICATION.name},${CaptureSource.ACCESSIBILITY.name}",
                merchant = "瑞幸咖啡(1008店)",
                category = "餐饮美食",
                accountName = "微信零钱",
                tradeNo = "4200002345202611271234567890",
                occurredAtMillis = T0,
                createdAtMillis = T0 + 2_000L,
                confirmedByUser = true,
                rawSummary = "微信支付 瑞幸咖啡 ¥32.00"
            ),
            TransactionEntity(
                id = 2L,
                amountCents = 1_250_000L,
                type = TransactionType.INCOME.name,
                platform = PaymentPlatform.BANK_CARD.name,
                captureSources = CaptureSource.BANK_SMS.name,
                merchant = "工商银行 代发工资",
                category = "工资收入",
                accountName = "银行储蓄卡",
                note = "11月工资",
                cardTail = "8899",
                balanceAfterCents = 2_860_000L,
                occurredAtMillis = T0 + 60 * MINUTE,
                createdAtMillis = T0 + 60 * MINUTE + 1_000L,
                rawSummary = "【工商银行】您尾号8899储蓄卡代发工资收入人民币12,500.00元，可用余额28,600.00元。"
            ),
            // ids 3-4 were deleted long before the upgrade
            TransactionEntity(
                id = 5L,
                amountCents = 1_999L,
                type = TransactionType.REFUND.name,
                platform = PaymentPlatform.ALIPAY.name,
                captureSources = CaptureSource.NOTIFICATION.name,
                merchant = "拼多多",
                category = "退款返现",
                accountName = "支付宝余额",
                note = "七天无理由退货 ✅",
                tradeNo = "2026112722001412345678901234",
                occurredAtMillis = T0 + 120 * MINUTE,
                createdAtMillis = T0 + 120 * MINUTE + 1_000L,
                confirmedByUser = true,
                rawSummary = "支付宝 退款到账 19.99元"
            )
        )

        val DELETED_V1_TRANSACTION = TransactionEntity(
            id = DELETED_TX_ID,
            amountCents = 800L,
            type = TransactionType.EXPENSE.name,
            platform = PaymentPlatform.WECHAT.name,
            captureSources = CaptureSource.OCR.name,
            merchant = "好友转账",
            category = "转账",
            accountName = "微信零钱",
            occurredAtMillis = T0 + 150 * MINUTE,
            createdAtMillis = T0 + 150 * MINUTE + 1_000L,
            rawSummary = "转账 ¥8.00"
        )

        val V1_ACCOUNTS = listOf(
            AccountEntity(id = 1L, name = "微信零钱", platform = PaymentPlatform.WECHAT.name, balanceCents = 15_800L, updatedAtMillis = T0),
            AccountEntity(
                id = 2L,
                name = "银行储蓄卡",
                platform = PaymentPlatform.BANK_CARD.name,
                balanceCents = 2_860_000L,
                cardTail = "8899",
                updatedAtMillis = T0 + 60 * MINUTE
            ),
            AccountEntity(
                id = 3L,
                name = "信用卡",
                platform = PaymentPlatform.BANK_CARD.name,
                balanceCents = -45_000L,
                cardTail = "1234",
                isCredit = true,
                updatedAtMillis = T0
            )
        )

        val V1_RULES = listOf(
            CategoryRuleEntity(id = 1L, keyword = "瑞幸", category = "餐饮美食", transactionType = TransactionType.EXPENSE.name, priority = 80),
            CategoryRuleEntity(id = 2L, keyword = "代发工资", category = "工资收入", transactionType = TransactionType.INCOME.name, priority = 90),
            CategoryRuleEntity(id = 3L, keyword = "滴滴", category = "交通出行", transactionType = null, priority = 50)
        )

        val V1_LOGS = listOf(
            RawCaptureLogEntity(
                id = 1L,
                source = CaptureSource.NOTIFICATION.name,
                packageOrSender = WECHAT_PKG,
                rawText = "微信支付 瑞幸咖啡 ¥32.00",
                outcome = "INSERTED",
                linkedTransactionId = 1L,
                createdAtMillis = T0 + 2_000L
            ),
            RawCaptureLogEntity(
                id = 2L,
                source = CaptureSource.ACCESSIBILITY.name,
                packageOrSender = WECHAT_PKG,
                rawText = "支付成功 ¥32.00 瑞幸咖啡",
                outcome = "DUPLICATE_IGNORED",
                detail = "同一笔交易的支付结果页",
                linkedTransactionId = 1L,
                createdAtMillis = T0 + 3_000L
            ),
            RawCaptureLogEntity(
                id = 3L,
                source = CaptureSource.BANK_SMS.name,
                packageOrSender = "95588",
                rawText = "【工商银行】您尾号8899储蓄卡代发工资收入人民币12,500.00元，可用余额28,600.00元。",
                outcome = "INSERTED",
                linkedTransactionId = 2L,
                createdAtMillis = T0 + 60 * MINUTE + 1_000L
            ),
            RawCaptureLogEntity(
                id = 4L,
                source = CaptureSource.OCR.name,
                packageOrSender = WECHAT_PKG,
                rawText = "转账 ¥8.00",
                outcome = "INSERTED",
                linkedTransactionId = DELETED_TX_ID,
                createdAtMillis = T0 + 150 * MINUTE + 1_000L
            )
        )

        val POST_UPGRADE_TRANSACTION = TransactionEntity(
            amountCents = 1_500L,
            type = TransactionType.EXPENSE.name,
            platform = PaymentPlatform.ALIPAY.name,
            captureSources = CaptureSource.NOTIFICATION.name,
            merchant = "滴滴出行",
            category = "交通出行",
            accountName = "支付宝余额",
            occurredAtMillis = T0 + 1_440 * MINUTE,
            createdAtMillis = T0 + 1_440 * MINUTE + 1_000L,
            rawSummary = "支付宝 滴滴出行 ¥15.00",
            originChannels = OriginChannels.walletNotif(ALIPAY_PKG)
        )
    }
}

/** Column values exactly as v1.6.1 stored them (Room persists Boolean as INTEGER 0/1; there is no originChannels yet). */
private fun TransactionEntity.toV1Row(): Map<String, Any?> {
    require(originChannels.isEmpty()) { "v1.6.1 had no originChannels column" }
    return linkedMapOf(
        "id" to id,
        "amountCents" to amountCents,
        "type" to type,
        "platform" to platform,
        "captureSources" to captureSources,
        "merchant" to merchant,
        "category" to category,
        "accountName" to accountName,
        "note" to note,
        "tradeNo" to tradeNo,
        "cardTail" to cardTail,
        "balanceAfterCents" to balanceAfterCents,
        "occurredAtMillis" to occurredAtMillis,
        "createdAtMillis" to createdAtMillis,
        "confirmedByUser" to if (confirmedByUser) 1L else 0L,
        "rawSummary" to rawSummary
    )
}

private fun AccountEntity.toRow(): Map<String, Any?> = linkedMapOf(
    "id" to id,
    "name" to name,
    "platform" to platform,
    "balanceCents" to balanceCents,
    "cardTail" to cardTail,
    "isCredit" to if (isCredit) 1L else 0L,
    "updatedAtMillis" to updatedAtMillis
)

private fun CategoryRuleEntity.toRow(): Map<String, Any?> = linkedMapOf(
    "id" to id,
    "keyword" to keyword,
    "category" to category,
    "transactionType" to transactionType,
    "priority" to priority
)

private fun RawCaptureLogEntity.toRow(): Map<String, Any?> = linkedMapOf(
    "id" to id,
    "source" to source,
    "packageOrSender" to packageOrSender,
    "rawText" to rawText,
    "outcome" to outcome,
    "detail" to detail,
    "linkedTransactionId" to linkedTransactionId,
    "createdAtMillis" to createdAtMillis
)

private fun SQLiteDatabase.insertRow(table: String, row: Map<String, Any?>) {
    val columns = row.keys.joinToString(",") { "`$it`" }
    val placeholders = row.keys.joinToString(",") { "?" }
    execSQL("INSERT INTO `$table` ($columns) VALUES ($placeholders)", row.values.toTypedArray())
}
