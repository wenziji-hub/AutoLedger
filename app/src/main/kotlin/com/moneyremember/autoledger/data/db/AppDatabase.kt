package com.moneyremember.autoledger.data.db

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.moneyremember.engine.model.PaymentPlatform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@Database(
    entities = [
        TransactionEntity::class,
        AccountEntity::class,
        CategoryRuleEntity::class,
        RawCaptureLogEntity::class
    ],
    version = 3,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {

    abstract fun transactionDao(): TransactionDao
    abstract fun accountDao(): AccountDao
    abstract fun categoryRuleDao(): CategoryRuleDao
    abstract fun rawCaptureLogDao(): RawCaptureLogDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE transactions ADD COLUMN originChannels TEXT NOT NULL DEFAULT ''")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE transactions ADD COLUMN transferFromAccount TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE transactions ADD COLUMN transferToAccount TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE accounts ADD COLUMN balanceAsOfMillis INTEGER NOT NULL DEFAULT 0")
            }
        }
        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: buildDatabase(context.applicationContext).also { INSTANCE = it }
            }
        }

        /** The production builder; exposed so migration tests exercise the exact wiring users get on upgrade. */
        @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
        internal fun buildDatabase(context: Context): AppDatabase {
            return Room.databaseBuilder(context, AppDatabase::class.java, "auto_ledger.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                .addCallback(object : Callback() {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        super.onCreate(db)
                        CoroutineScope(Dispatchers.IO).launch {
                            seedDefaultAccounts(getInstance(context).accountDao())
                        }
                    }
                })
                .build()
        }

        suspend fun seedDefaultAccounts(accountDao: AccountDao) {
            val defaults = listOf(
                AccountEntity(name = "微信零钱", platform = PaymentPlatform.WECHAT.name),
                AccountEntity(name = "微信零钱通", platform = PaymentPlatform.WECHAT.name),
                AccountEntity(name = "支付宝余额", platform = PaymentPlatform.ALIPAY.name),
                AccountEntity(name = "余额宝", platform = PaymentPlatform.ALIPAY.name),
                AccountEntity(name = "支付宝花呗", platform = PaymentPlatform.ALIPAY.name, isCredit = true),
                AccountEntity(name = "银行储蓄卡", platform = PaymentPlatform.BANK_CARD.name),
                AccountEntity(name = "信用卡", platform = PaymentPlatform.BANK_CARD.name, isCredit = true),
                AccountEntity(name = "现金", platform = PaymentPlatform.OTHER.name)
            )
            defaults.forEach { accountDao.insertIgnore(it) }
        }
    }
}
