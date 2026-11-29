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

object OriginChannels {
    const val BANK_SMS = "bank_sms"
    const val WECHAT_SERVICE_CARD = "wechat_service_card"
    const val WECHAT_WALLET_DETAIL = "wechat_wallet_detail"

    const val PREFIX_SMS_NOTIF = "sms_notif:"
    const val PREFIX_BANK_NOTIF = "bank_notif:"
    const val PREFIX_CARD_RAIL_NOTIF = "card_rail_notif:"
    const val PREFIX_CARD_RAIL_SCREEN = "card_rail_screen:"
    const val PREFIX_MERCHANT_NOTIF = "merchant_notif:"
    const val PREFIX_MERCHANT_SCREEN = "merchant_screen:"
    const val PREFIX_WALLET_NOTIF = "wallet_notif:"
    const val PREFIX_WALLET_SCREEN = "wallet_screen:"
    const val PREFIX_WALLET_OCR = "wallet_ocr:"
    const val PREFIX_WALLET_CHAT = "wallet_chat:"
    const val PREFIX_A11Y_TOAST = "a11y_toast:"
    const val PREFIX_A11Y_ANNOUNCE = "a11y_announce:"
    const val PREFIX_BILL_IMPORT = "bill_import:"

    fun smsNotif(pkg: String): String = "$PREFIX_SMS_NOTIF$pkg"
    fun bankNotif(pkg: String): String = "$PREFIX_BANK_NOTIF$pkg"
    fun cardRailNotif(pkg: String): String = "$PREFIX_CARD_RAIL_NOTIF$pkg"
    fun cardRailScreen(pkg: String): String = "$PREFIX_CARD_RAIL_SCREEN$pkg"
    fun merchantNotif(pkg: String): String = "$PREFIX_MERCHANT_NOTIF$pkg"
    fun merchantScreen(pkg: String): String = "$PREFIX_MERCHANT_SCREEN$pkg"
    fun walletNotif(pkg: String, subChannel: String = ""): String =
        if (subChannel.isBlank()) "$PREFIX_WALLET_NOTIF$pkg" else "$PREFIX_WALLET_NOTIF$pkg:$subChannel"
    fun walletScreen(pkg: String): String = "$PREFIX_WALLET_SCREEN$pkg"
    fun walletOcr(pkg: String): String = "$PREFIX_WALLET_OCR$pkg"
    fun walletChat(pkg: String): String = "$PREFIX_WALLET_CHAT$pkg"
    fun a11yToast(pkg: String): String = "$PREFIX_A11Y_TOAST$pkg"
    fun a11yAnnounce(pkg: String): String = "$PREFIX_A11Y_ANNOUNCE$pkg"
    fun billImport(platform: PaymentPlatform): String = "$PREFIX_BILL_IMPORT${platform.name.lowercase()}"

    fun isBankChannel(channel: String): Boolean =
        channel == BANK_SMS ||
            channel.startsWith(PREFIX_SMS_NOTIF) ||
            channel.startsWith(PREFIX_BANK_NOTIF)

    fun isCardRailChannel(channel: String): Boolean =
        channel.startsWith(PREFIX_CARD_RAIL_NOTIF) ||
            channel.startsWith(PREFIX_CARD_RAIL_SCREEN)

    fun isMerchantAppChannel(channel: String): Boolean =
        channel.startsWith(PREFIX_MERCHANT_NOTIF) ||
            channel.startsWith(PREFIX_MERCHANT_SCREEN)

    fun isWalletChannel(channel: String): Boolean =
        channel.startsWith(PREFIX_WALLET_NOTIF) ||
            channel.startsWith(PREFIX_WALLET_SCREEN) ||
            channel.startsWith(PREFIX_WALLET_OCR) ||
            channel.startsWith(PREFIX_WALLET_CHAT) ||
            channel == WECHAT_SERVICE_CARD ||
            channel == WECHAT_WALLET_DETAIL

    fun isToastOrAnnounceChannel(channel: String): Boolean =
        channel.startsWith(PREFIX_A11Y_TOAST) ||
            channel.startsWith(PREFIX_A11Y_ANNOUNCE)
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
    val rawSummary: String = "",
    val originChannel: String = "",
    /**
     * Own-account movement legs for [TransactionType.TRANSFER] (e.g. 微信零钱 -> 建设银行储蓄卡(1234) on a 零钱提现).
     * Blank means "that side is unknown"; the money leaves [transferFromAccount] and arrives in [transferToAccount].
     */
    val transferFromAccount: String = "",
    val transferToAccount: String = ""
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
    val sources: Set<CaptureSource> = emptySet(),
    val originChannels: Set<String> = emptySet(),
    val transferFromAccount: String = "",
    val transferToAccount: String = ""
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
        val reason: String,
        val mergedPlatform: PaymentPlatform? = null,
        val mergedType: TransactionType? = null,
        val addedOriginChannel: String = "",
        val mergedTransferFromAccount: String = "",
        val mergedTransferToAccount: String = ""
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
