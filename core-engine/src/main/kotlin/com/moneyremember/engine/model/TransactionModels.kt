package com.moneyremember.engine.model

import java.math.BigDecimal
import java.math.RoundingMode

enum class TransactionType(val label: String) {
    EXPENSE("支出"),
    INCOME("收入"),
    TRANSFER("转账"),
    REFUND("退款")
}

enum class PaymentPlatform(val label: String) {
    WECHAT("微信"),
    ALIPAY("支付宝"),
    UNIONPAY("云闪付"),
    BANK_CARD("银行卡"),
    MEITUAN("美团"),
    JD_PAY("京东"),
    OTHER("其他")
}

enum class CaptureSource(val label: String) {
    ACCESSIBILITY("无障碍"),
    OCR("离线OCR"),
    NOTIFICATION("通知监听"),
    BANK_SMS("银行短信"),
    BILL_IMPORT("账单导入"),
    MANUAL("手动记账")
}

data class RawNotificationEvent(
    val packageName: String,
    val title: String,
    val content: String,
    val subText: String = "",
    val timestampMillis: Long
)

data class RawAccessibilityEvent(
    val packageName: String,
    val className: String = "",
    val screenTexts: List<String>,
    val timestampMillis: Long
)

data class RawSmsEvent(
    val sender: String,
    val body: String,
    val timestampMillis: Long
)

data class ParsedTransaction(
    val amountCents: Long,
    val type: TransactionType,
    val platform: PaymentPlatform,
    val captureSource: CaptureSource,
    val merchant: String,
    val accountHint: String,
    val category: String = "",
    val note: String = "",
    val tradeNo: String? = null,
    val cardTail: String? = null,
    val balanceAfterCents: Long? = null,
    val occurredAtMillis: Long,
    val confidence: Float = 0.9f,
    val rawSummary: String = ""
)

data class CategoryRule(
    val keyword: String,
    val category: String,
    val type: TransactionType? = null,
    val priority: Int = 0
)

data class ExistingRecordSnapshot(
    val id: Long,
    val amountCents: Long,
    val type: TransactionType,
    val platform: PaymentPlatform,
    val merchant: String,
    val accountHint: String,
    val tradeNo: String? = null,
    val cardTail: String? = null,
    val balanceAfterCents: Long? = null,
    val occurredAtMillis: Long,
    val sources: Set<CaptureSource> = emptySet()
)

sealed class DeduplicationDecision {
    data class InsertNew(val transaction: ParsedTransaction) : DeduplicationDecision()

    data class MergeWithExisting(
        val existingId: Long,
        val mergedMerchant: String,
        val mergedAccountHint: String,
        val mergedTradeNo: String?,
        val mergedCardTail: String?,
        val mergedBalanceAfterCents: Long?,
        val addedSource: CaptureSource,
        val reason: String
    ) : DeduplicationDecision()

    data class IgnoreDuplicate(
        val existingId: Long,
        val reason: String
    ) : DeduplicationDecision()
}

data class BillImportParseResult(
    val sourceLabel: String,
    val parsedTransactions: List<ParsedTransaction>,
    val skippedRows: Int,
    val failedRows: Int
)

data class ReconciliationReport(
    val sourceLabel: String,
    val toInsert: List<ParsedTransaction>,
    val toMerge: List<DeduplicationDecision.MergeWithExisting>,
    val duplicatesSkipped: Int,
    val ignoredRows: Int
)

object MoneyFormat {
    fun formatYuan(amountCents: Long, withSymbol: Boolean = true): String {
        val bd = BigDecimal.valueOf(amountCents).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP)
        val plain = bd.toPlainString()
        return if (withSymbol) "¥$plain" else plain
    }

    fun parseYuanToCents(raw: String): Long? {
        val cleaned = raw
            .replace(",", "")
            .replace("，", "")
            .replace("¥", "")
            .replace("￥", "")
            .replace("+", "")
            .replace("-", "")
            .trim()
        if (cleaned.isEmpty()) return null
        return try {
            val bd = BigDecimal(cleaned)
            val cents = bd.multiply(BigDecimal.valueOf(100)).setScale(0, RoundingMode.HALF_UP).longValueExact()
            if (cents > 0L) cents else null
        } catch (_: Exception) {
            null
        }
    }
}
