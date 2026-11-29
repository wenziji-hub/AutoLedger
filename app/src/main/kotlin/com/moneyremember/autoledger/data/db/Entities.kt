package com.moneyremember.autoledger.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.CategoryRule
import com.moneyremember.engine.model.ExistingRecordSnapshot
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.TransactionType

@Entity(
    tableName = "transactions",
    indices = [
        Index(value = ["occurredAtMillis"]),
        Index(value = ["tradeNo"]),
        Index(value = ["type", "occurredAtMillis"])
    ]
)
data class TransactionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val amountCents: Long,
    val type: String,
    val platform: String,
    val captureSources: String,
    val merchant: String,
    val category: String,
    val accountName: String,
    val note: String = "",
    val tradeNo: String? = null,
    val cardTail: String? = null,
    val balanceAfterCents: Long? = null,
    val occurredAtMillis: Long,
    val createdAtMillis: Long = System.currentTimeMillis(),
    val confirmedByUser: Boolean = false,
    val rawSummary: String = "",
    @ColumnInfo(defaultValue = "")
    val originChannels: String = "",
    @ColumnInfo(defaultValue = "")
    val transferFromAccount: String = "",
    @ColumnInfo(defaultValue = "")
    val transferToAccount: String = ""
) {
    fun txType(): TransactionType = runCatching { TransactionType.valueOf(type) }.getOrDefault(TransactionType.EXPENSE)

    fun txPlatform(): PaymentPlatform = runCatching { PaymentPlatform.valueOf(platform) }.getOrDefault(PaymentPlatform.OTHER)

    fun sourceSet(): Set<CaptureSource> = captureSources
        .split(",")
        .mapNotNull { token -> runCatching { CaptureSource.valueOf(token.trim()) }.getOrNull() }
        .toSet()

    fun originChannelSet(): Set<String> = originChannels
        .split(",")
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toSet()

    fun toSnapshot(): ExistingRecordSnapshot = ExistingRecordSnapshot(
        id = id,
        amountCents = amountCents,
        type = txType(),
        platform = txPlatform(),
        merchant = merchant,
        accountHint = accountName,
        tradeNo = tradeNo,
        cardTail = cardTail,
        balanceAfterCents = balanceAfterCents,
        occurredAtMillis = occurredAtMillis,
        sources = sourceSet(),
        originChannels = originChannelSet(),
        transferFromAccount = transferFromAccount,
        transferToAccount = transferToAccount
    )
}

@Entity(
    tableName = "accounts",
    indices = [Index(value = ["name"], unique = true)]
)
data class AccountEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val name: String,
    val platform: String,
    val balanceCents: Long = 0L,
    val cardTail: String? = null,
    val isCredit: Boolean = false,
    val updatedAtMillis: Long = System.currentTimeMillis(),
    @ColumnInfo(defaultValue = "0")
    val balanceAsOfMillis: Long = 0L
)

@Entity(tableName = "category_rules")
data class CategoryRuleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val keyword: String,
    val category: String,
    val transactionType: String? = null,
    val priority: Int = 50
) {
    fun toEngineRule(): CategoryRule = CategoryRule(
        keyword = keyword,
        category = category,
        type = transactionType?.let { runCatching { TransactionType.valueOf(it) }.getOrNull() },
        priority = priority
    )
}

@Entity(
    tableName = "raw_capture_logs",
    indices = [Index(value = ["createdAtMillis"])]
)
data class RawCaptureLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val source: String,
    val packageOrSender: String,
    val rawText: String,
    val outcome: String,
    val detail: String = "",
    val linkedTransactionId: Long? = null,
    val createdAtMillis: Long = System.currentTimeMillis()
)
