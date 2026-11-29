package com.moneyremember.autoledger.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

data class CategorySumRow(
    val category: String,
    val totalCents: Long,
    val count: Int
)

@Dao
interface TransactionDao {

    @Query("SELECT * FROM transactions ORDER BY occurredAtMillis DESC, id DESC")
    fun observeAll(): Flow<List<TransactionEntity>>

    @Query("SELECT * FROM transactions WHERE occurredAtMillis BETWEEN :startMillis AND :endMillis ORDER BY occurredAtMillis DESC, id DESC")
    fun observeInRange(startMillis: Long, endMillis: Long): Flow<List<TransactionEntity>>

    @Query("SELECT * FROM transactions WHERE occurredAtMillis BETWEEN :startMillis AND :endMillis")
    suspend fun getInRange(startMillis: Long, endMillis: Long): List<TransactionEntity>

    @Query("SELECT * FROM transactions WHERE tradeNo = :tradeNo LIMIT 1")
    suspend fun findByTradeNo(tradeNo: String): TransactionEntity?

    @Query("SELECT * FROM transactions WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): TransactionEntity?

    @Query("SELECT * FROM transactions ORDER BY occurredAtMillis DESC")
    suspend fun getAllOnce(): List<TransactionEntity>

    @Query("SELECT COALESCE(SUM(amountCents), 0) FROM transactions WHERE type = :type AND occurredAtMillis BETWEEN :startMillis AND :endMillis")
    fun observeTotalByType(type: String, startMillis: Long, endMillis: Long): Flow<Long>

    @Query("SELECT COUNT(*) FROM transactions WHERE occurredAtMillis BETWEEN :startMillis AND :endMillis")
    suspend fun countInRange(startMillis: Long, endMillis: Long): Int

    @Query("SELECT COALESCE(SUM(amountCents), 0) FROM transactions WHERE type = 'EXPENSE' AND occurredAtMillis BETWEEN :startMillis AND :endMillis")
    suspend fun sumExpenseInRange(startMillis: Long, endMillis: Long): Long

    @Query(
        "SELECT category, SUM(amountCents) AS totalCents, COUNT(*) AS count " +
            "FROM transactions WHERE type = :type AND occurredAtMillis BETWEEN :startMillis AND :endMillis " +
            "GROUP BY category ORDER BY totalCents DESC"
    )
    fun observeCategorySummary(type: String, startMillis: Long, endMillis: Long): Flow<List<CategorySumRow>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: TransactionEntity): Long

    @Update
    suspend fun update(entity: TransactionEntity)

    @Delete
    suspend fun delete(entity: TransactionEntity)

    @Query("DELETE FROM transactions WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("UPDATE transactions SET category = :category, confirmedByUser = 1 WHERE id = :id")
    suspend fun updateCategory(id: Long, category: String)

    @Query("UPDATE transactions SET accountName = :accountName, confirmedByUser = 1 WHERE id = :id")
    suspend fun updateAccount(id: Long, accountName: String)

    @Query("UPDATE transactions SET type = :type, confirmedByUser = 1 WHERE id = :id")
    suspend fun updateType(id: Long, type: String)

    @Query("UPDATE transactions SET note = :note, confirmedByUser = 1 WHERE id = :id")
    suspend fun updateNote(id: Long, note: String)

    @Query("UPDATE transactions SET confirmedByUser = 1 WHERE id = :id")
    suspend fun markConfirmed(id: Long)
}

@Dao
interface AccountDao {

    @Query("SELECT * FROM accounts ORDER BY id ASC")
    fun observeAll(): Flow<List<AccountEntity>>

    @Query("SELECT * FROM accounts ORDER BY id ASC")
    suspend fun getAllOnce(): List<AccountEntity>

    @Query("SELECT * FROM accounts WHERE name = :name LIMIT 1")
    suspend fun findByName(name: String): AccountEntity?

    @Query("SELECT * FROM accounts WHERE cardTail = :cardTail LIMIT 1")
    suspend fun findByCardTail(cardTail: String): AccountEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(account: AccountEntity): Long

    @Update
    suspend fun update(account: AccountEntity)

    @Query("UPDATE accounts SET balanceCents = balanceCents + :deltaCents, updatedAtMillis = :now WHERE id = :id")
    suspend fun adjustBalance(id: Long, deltaCents: Long, now: Long = System.currentTimeMillis())

    @Query("UPDATE accounts SET balanceCents = :balanceCents, balanceAsOfMillis = :asOfMillis, updatedAtMillis = :now WHERE id = :id")
    suspend fun setBalance(
        id: Long,
        balanceCents: Long,
        asOfMillis: Long = System.currentTimeMillis(),
        now: Long = System.currentTimeMillis()
    )

    @Query("DELETE FROM accounts WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>): Int

    @Query("UPDATE accounts SET balanceCents = 0, balanceAsOfMillis = :asOfMillis, updatedAtMillis = :now WHERE id IN (:ids)")
    suspend fun zeroBalancesByIds(
        ids: List<Long>,
        asOfMillis: Long = System.currentTimeMillis(),
        now: Long = System.currentTimeMillis()
    ): Int
}
@Dao
interface CategoryRuleDao {

    @Query("SELECT * FROM category_rules ORDER BY priority DESC, id DESC")
    fun observeAll(): Flow<List<CategoryRuleEntity>>

    @Query("SELECT * FROM category_rules ORDER BY priority DESC, id DESC")
    suspend fun getAllOnce(): List<CategoryRuleEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(rule: CategoryRuleEntity): Long

    @Query("DELETE FROM category_rules WHERE id = :id")
    suspend fun deleteById(id: Long)
}

@Dao
interface RawCaptureLogDao {

    @Query("SELECT * FROM raw_capture_logs ORDER BY createdAtMillis DESC, id DESC LIMIT 100")
    fun observeRecent(): Flow<List<RawCaptureLogEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(log: RawCaptureLogEntity): Long

    @Query("DELETE FROM raw_capture_logs WHERE id NOT IN (SELECT id FROM raw_capture_logs ORDER BY createdAtMillis DESC LIMIT 200)")
    suspend fun pruneOldLogs()

    @Query("DELETE FROM raw_capture_logs")
    suspend fun clearAll()
}
