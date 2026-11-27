package com.moneyremember.engine.parser

import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.RawNotificationEvent
import com.moneyremember.engine.model.RawSmsEvent
import com.moneyremember.engine.model.TransactionType

object GenericPaymentNotificationParser {

    private val smsPackages = setOf(
        "com.android.mms",
        "com.google.android.apps.messaging",
        "com.samsung.android.messaging",
        "com.huawei.message",
        "com.hihonor.mms",
        "com.xiaomi.mms",
        "com.coloros.mms",
        "com.oplus.mms",
        "com.vivo.message",
        "com.meizu.mms"
    )

    private val bankAppPackages = mapOf(
        "com.unionpay" to Pair(PaymentPlatform.UNIONPAY, "云闪付"),
        "cmb.pb" to Pair(PaymentPlatform.BANK_CARD, "招商银行"),
        "com.cmbchina.ccd.pluto.cmbActivity" to Pair(PaymentPlatform.BANK_CARD, "掌上生活"),
        "com.icbc" to Pair(PaymentPlatform.BANK_CARD, "工商银行"),
        "com.chinamworld.main" to Pair(PaymentPlatform.BANK_CARD, "建设银行"),
        "com.android.bankabc" to Pair(PaymentPlatform.BANK_CARD, "农业银行"),
        "com.chinamworld.bocmbci" to Pair(PaymentPlatform.BANK_CARD, "中国银行"),
        "com.bankcomm.Bankcomm" to Pair(PaymentPlatform.BANK_CARD, "交通银行"),
        "com.yitong.mbank.psbc" to Pair(PaymentPlatform.BANK_CARD, "邮储银行"),
        "com.pingan.paces.ccms" to Pair(PaymentPlatform.BANK_CARD, "平安口袋银行"),
        "com.ecitic.bank.mobile" to Pair(PaymentPlatform.BANK_CARD, "中信银行"),
        "cn.com.spdb.mobilebank.per" to Pair(PaymentPlatform.BANK_CARD, "浦发银行"),
        "com.cib.cibmb" to Pair(PaymentPlatform.BANK_CARD, "兴业银行"),
        "com.sankuai.meituan" to Pair(PaymentPlatform.MEITUAN, "美团"),
        "com.jingdong.app.mall" to Pair(PaymentPlatform.JD_PAY, "京东")
    )

    private val ignoreKeywords = listOf(
        "验证码", "失败", "余额不足", "立减", "优惠券", "抽奖", "提额", "分期", "待付款", "账单已出"
    )

    fun isKnownPackage(packageName: String): Boolean {
        return packageName == WeChatNotificationParser.PACKAGE_WECHAT ||
            packageName == AlipayNotificationParser.PACKAGE_ALIPAY ||
            packageName in smsPackages ||
            packageName in bankAppPackages
    }

    fun parse(event: RawNotificationEvent): ParsedTransaction? {
        // 1. SMS app notification fallback (works even if RECEIVE_SMS permission isn't granted!)
        if (event.packageName in smsPackages) {
            val smsBody = "${event.title} ${event.content}".trim()
            return BankSmsParser.parse(
                RawSmsEvent(
                    sender = event.title,
                    body = smsBody,
                    timestampMillis = event.timestampMillis
                ),
                sourceOverride = CaptureSource.NOTIFICATION
            )
        }

        // 2. Bank / UnionPay / Meituan / JD app push notifications
        val bankMeta = bankAppPackages[event.packageName] ?: return null
        val combined = "${event.title} ${event.content} ${event.subText}".trim()
        if (combined.isBlank()) return null
        if (ignoreKeywords.any { combined.contains(it) }) return null

        // First try BankSmsParser logic if the bank app push mirrors SMS text
        BankSmsParser.parse(
            RawSmsEvent(
                sender = bankMeta.second,
                body = "【${bankMeta.second}】$combined",
                timestampMillis = event.timestampMillis
            ),
            sourceOverride = CaptureSource.NOTIFICATION
        )?.let { parsed ->
            return parsed.copy(
                platform = if (bankMeta.first != PaymentPlatform.BANK_CARD && parsed.platform == PaymentPlatform.BANK_CARD) {
                    bankMeta.first
                } else {
                    parsed.platform
                }
            )
        }

        val amountCents = AmountExtractor.extractPrimaryAmountCents(combined) ?: return null
        val type = when {
            combined.contains("退款") || combined.contains("退回") -> TransactionType.REFUND
            combined.contains("还款") -> TransactionType.TRANSFER
            combined.contains("收入") || combined.contains("入账") || combined.contains("收款") || combined.contains("到账") ->
                TransactionType.INCOME
            combined.contains("消费") || combined.contains("支付") || combined.contains("付款") || combined.contains("扣款") || combined.contains("支出") ->
                TransactionType.EXPENSE
            else -> return null
        }

        val cardTail = AmountExtractor.extractCardTail(combined)
        val accountHint = if (cardTail != null) "${bankMeta.second}($cardTail)" else bankMeta.second
        val cleanTitle = event.title.trim()
        val isGenericBankTitle = cleanTitle.isBlank() ||
            cleanTitle.length > 18 ||
            cleanTitle.endsWith("提醒") ||
            cleanTitle.endsWith("通知") ||
            cleanTitle == bankMeta.second
        val resolvedMerchant = if (!isGenericBankTitle) {
            cleanTitle
        } else {
            val suffix = when (type) {
                TransactionType.INCOME -> "入账"
                TransactionType.REFUND -> "退款"
                TransactionType.TRANSFER -> "转账"
                TransactionType.EXPENSE -> "消费"
            }
            "${bankMeta.second}$suffix"
        }

        return ParsedTransaction(
            amountCents = amountCents,
            type = type,
            platform = bankMeta.first,
            captureSource = CaptureSource.NOTIFICATION,
            merchant = resolvedMerchant,
            accountHint = accountHint,
            cardTail = cardTail,
            balanceAfterCents = AmountExtractor.extractBalanceCents(combined),
            occurredAtMillis = event.timestampMillis,
            confidence = 0.88f,
            rawSummary = combined.take(160)
        )
    }
}
