package com.moneyremember.engine.parser

import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.OriginChannels
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.RawNotificationEvent
import com.moneyremember.engine.model.TransactionType

object AlipayNotificationParser {

    const val PACKAGE_ALIPAY = "com.eg.android.AlipayGphone"

    private val ignoreKeywords = listOf(
        "验证码", "蚂蚁森林", "蚂蚁庄园", "待付款", "待支付", "支付失败", "扣款失败",
        "余额不足", "优惠券", "消费券", "红包雨", "借呗", "额度", "账单已出",
        "即将扣款", "还款提醒", "到期提醒", "积分", "运动步数", "好友动态", "芭芭农场"
    )

    private val transferKeywords = listOf(
        "花呗还款", "信用卡还款", "提现到银行卡", "提现成功", "余额宝转入",
        "余额宝转出", "转入余额宝", "转出到银行卡", "余额充值"
    )

    private val refundKeywords = listOf(
        "退款成功", "收到退款", "退款到账", "已退回", "退回花呗", "退回余额", "退回余额宝"
    )

    private val incomeKeywords = listOf(
        "支付宝到账", "你已成功收款", "成功收款", "收钱码收款", "收到一笔转账",
        "向你转账", "已转入余额", "余额宝昨日收益", "余额宝收益", "收款到账", "收益到账"
    )

    private val expenseKeywords = listOf(
        "成功付款", "已成功付款", "付款成功", "支付成功", "成功向",
        "花呗消费", "支出", "扣款", "代扣", "自动扣款", "免密支付",
        "出行扣款", "消费", "付款", "扣费"
    )

    private val merchantPatterns = listOf(
        Regex("""(?:收款方|商户|商家|商品说明)[:：\s]*([^\s,，。；;！!]+)"""),
        Regex("""(?:成功)?向([^\s,，。；;]{1,24}?)(?:付款|支付|转账)"""),
        Regex("""(?:在|于)([^在于\s,，。；;]{1,24}?)(?:消费|付款|支付|扣款)"""),
        Regex("""([^\s:：,，]{1,20})(?:代扣|自动扣款|免密支付|出行扣款)""")
    )

    fun parse(event: RawNotificationEvent): ParsedTransaction? {
        if (event.packageName != PACKAGE_ALIPAY) return null
        val title = event.title.trim()
        val content = event.content.trim()
        val subText = event.subText.trim()

        val splitLines = content.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (splitLines.size > 1) {
            for (line in splitLines.asReversed()) {
                parseSingleText(title, line, listOf(title, line).filter { it.isNotEmpty() }.joinToString(" "), event.timestampMillis)
                    ?.let { return it }
            }
        }
        val combined = listOf(title, content, subText)
            .filter { it.isNotEmpty() }
            .joinToString(" ")
        return parseSingleText(title, content, combined, event.timestampMillis)
    }

    private fun parseSingleText(
        title: String,
        content: String,
        combined: String,
        timestampMillis: Long
    ): ParsedTransaction? {
        if (combined.isBlank()) return null
        if (ignoreKeywords.any { combined.contains(it) }) return null

        val amountCents = AmountExtractor.extractPrimaryAmountCents(combined) ?: return null

        val type = when {
            transferKeywords.any { combined.contains(it) } -> TransactionType.TRANSFER
            refundKeywords.any { combined.contains(it) } -> TransactionType.REFUND
            incomeKeywords.any { combined.contains(it) } -> TransactionType.INCOME
            expenseKeywords.any { combined.contains(it) } -> TransactionType.EXPENSE
            else -> return null
        }

        val merchant = extractMerchant(combined, type)
        val accountHint = extractAccountHint(combined)
        val cardTail = AmountExtractor.extractCardTail(combined)
        val tradeNo = AmountExtractor.extractTradeNo(combined)

        val originChannel = when (title) {
            "应用内通知" -> OriginChannels.a11yToast(PACKAGE_ALIPAY)
            "无障碍播报" -> OriginChannels.a11yAnnounce(PACKAGE_ALIPAY)
            else -> OriginChannels.walletNotif(PACKAGE_ALIPAY)
        }
        val (transferFrom, transferTo) = inferTransferLegs(combined, type)

        return ParsedTransaction(
            amountCents = amountCents,
            type = type,
            platform = PaymentPlatform.ALIPAY,
            captureSource = CaptureSource.NOTIFICATION,
            merchant = merchant,
            accountHint = accountHint,
            tradeNo = tradeNo,
            cardTail = cardTail,
            occurredAtMillis = timestampMillis,
            confidence = 0.93f,
            rawSummary = "$title | $content".take(160),
            originChannel = originChannel,
            transferFromAccount = transferFrom,
            transferToAccount = transferTo
        )
    }

    private fun inferTransferLegs(text: String, type: TransactionType): Pair<String, String> {
        if (type != TransactionType.TRANSFER) return "" to ""
        val bankHint = AmountExtractor.extractBankAccountHint(text).orEmpty()
        return when {
            text.contains("提现") -> {
                val from = if (text.contains("余额宝")) "余额宝" else "支付宝余额"
                from to bankHint
            }
            text.contains("转入余额宝") || text.contains("余额宝转入") -> (bankHint.ifBlank { "支付宝余额" }) to "余额宝"
            text.contains("余额宝转出") || text.contains("转出至余额") -> "余额宝" to (bankHint.ifBlank { "支付宝余额" })
            text.contains("充值") && text.contains("余额") -> bankHint to "支付宝余额"
            else -> "" to ""
        }
    }

    private fun extractMerchant(combined: String, type: TransactionType): String {
        for (pattern in merchantPatterns) {
            for (match in pattern.findAll(combined)) {
                val candidate = match.groupValues.getOrNull(1)?.trim()
                if (!candidate.isNullOrBlank() &&
                    candidate !in listOf("支付宝", "花呗", "余额宝") &&
                    !AmountExtractor.isBankCardMerchantPlaceholder(candidate) &&
                    !AmountExtractor.isDateLikeMerchantCandidate(candidate)
                ) {
                    return candidate
                }
            }
        }
        return when (type) {
            TransactionType.INCOME -> {
                if (combined.contains("余额宝")) "余额宝收益"
                else if (combined.contains("收钱码")) "支付宝收钱码"
                else "支付宝收款"
            }
            TransactionType.REFUND -> "支付宝退款"
            TransactionType.TRANSFER -> {
                when {
                    combined.contains("花呗还款") -> "花呗还款"
                    combined.contains("信用卡还款") -> "支付宝信用卡还款"
                    combined.contains("余额宝") -> "余额宝划转"
                    combined.contains("提现") -> "支付宝提现"
                    else -> "支付宝内部转账"
                }
            }
            TransactionType.EXPENSE -> {
                if (combined.contains("出行") || combined.contains("乘车")) "支付宝出行"
                else if (combined.contains("花呗")) "花呗消费"
                else "支付宝付款"
            }
        }
    }

    private fun extractAccountHint(text: String): String {
        AmountExtractor.extractBankAccountHint(text)?.let { return it }
        return when {
            text.contains("花呗") -> "支付宝花呗"
            text.contains("余额宝") -> "余额宝"
            text.contains("亲情卡") -> "支付宝亲情卡"
            text.contains("余额") -> "支付宝余额"
            else -> "支付宝"
        }
    }
}
