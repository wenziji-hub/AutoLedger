package com.moneyremember.engine.parser

import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.OriginChannels
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.RawSmsEvent
import com.moneyremember.engine.model.TransactionType

object BankSmsParser {

    private val bankHeaderRegex = Regex("""[【\[]([^】\]]{2,16})[】\]]""")

    private val knownBanks = listOf(
        "招商银行", "工商银行", "中国工商银行", "建设银行", "中国建设银行",
        "农业银行", "中国农业银行", "中国银行", "交通银行", "邮储银行", "中国邮政储蓄银行",
        "平安银行", "中信银行", "浦发银行", "兴业银行", "民生银行", "光大银行",
        "广发银行", "华夏银行", "北京银行", "上海银行", "宁波银行", "江苏银行",
        "网商银行", "微众银行", "浙商银行", "杭州银行", "南京银行", "成都银行",
        "银联", "云闪付", "招行信用卡", "建行龙卡", "交行信用卡", "工银"
    )

    private val ignoreKeywords = listOf(
        "验证码", "校验码", "动态密码", "确认码", "登录密码", "支付密码",
        "失败", "余额不足", "额度", "提额", "分期", "最低还款", "本期账单",
        "账单金额", "最后还款日", "提醒您按时还款", "贷款", "授信", "抽奖", "积分兑换",
        "即将到期", "回TD", "退订"
    )

    private val refundKeywords = listOf("退款", "退货", "冲正", "退回", "撤销交易")
    private val transferKeywords = listOf("还信用卡", "信用卡还款", "本行互转", "同名转账", "还款入账", "自动还款")
    private val incomeKeywords = listOf("收入", "入账", "存入", "工资", "代发", "转入", "收款", "结息", "分红", "到账")
    private val expenseKeywords = listOf(
        "消费", "支出", "扣款", "扣费", "付款", "支付", "快捷支付", "网上支付",
        "POS", "取现", "取款", "代扣", "转出", "划款", "支取", "刷卡"
    )

    private val smsMerchantRegexes = listOf(
        Regex("""(?:在|于)([^在于\s,，。；;]{2,20}?)(?:消费|支出|支付|刷卡|扣款)"""),
        Regex("""(?:对方户名|收款方|商户|附言|摘要)[:：\s]*([^\s,，。；;]+)""")
    )

    fun parse(event: RawSmsEvent, sourceOverride: CaptureSource = CaptureSource.BANK_SMS): ParsedTransaction? {
        val body = event.body.trim()
        if (body.length < 10) return null
        if (ignoreKeywords.any { body.contains(it) }) return null

        val bankName = detectBankName(body) ?: return null

        val amountCents = AmountExtractor.extractPrimaryAmountCents(body, excludeBalanceClause = true) ?: return null

        val type = classifyType(body) ?: return null
        val cardTail = AmountExtractor.extractCardTail(body)
        val balanceAfterCents = AmountExtractor.extractBalanceCents(body)
        val platform = detectUnderlyingPlatform(body)
        val accountHint = buildAccountHint(bankName, body, cardTail)
        val merchant = extractMerchant(body, bankName, platform, type)

        return ParsedTransaction(
            amountCents = amountCents,
            type = type,
            platform = platform,
            captureSource = sourceOverride,
            merchant = merchant,
            accountHint = accountHint,
            cardTail = cardTail,
            balanceAfterCents = balanceAfterCents,
            occurredAtMillis = event.timestampMillis,
            confidence = 0.90f,
            rawSummary = body.take(160),
            originChannel = if (sourceOverride == CaptureSource.BANK_SMS) OriginChannels.BANK_SMS else ""
        )
    }

    private fun detectBankName(body: String): String? {
        bankHeaderRegex.findAll(body).forEach { match ->
            val tag = match.groupValues[1].trim()
            if (knownBanks.any { tag.contains(it) } || tag.endsWith("银行") || tag.contains("信用卡")) {
                return normalizeBankName(tag)
            }
        }
        knownBanks.firstOrNull { body.contains(it) }?.let { return normalizeBankName(it) }
        return null
    }

    private fun normalizeBankName(raw: String): String {
        return raw
            .removePrefix("中国")
            .replace("邮政储蓄银行", "邮储银行")
            .replace("工银e生活", "工商银行")
            .replace("工银", "工商银行")
            .replace("招行信用卡", "招商银行信用卡")
            .replace("建行龙卡", "建设银行信用卡")
            .replace("交行信用卡", "交通银行信用卡")
    }

    private fun classifyType(body: String): TransactionType? {
        // Strip balance clause before checking keywords so "余额" doesn't confuse anything
        val core = body.substringBefore("余额")
        return when {
            refundKeywords.any { core.contains(it) } -> TransactionType.REFUND
            transferKeywords.any { core.contains(it) } -> TransactionType.TRANSFER
            // Check expense before generic "到账" when phrase says "跨行转出"
            expenseKeywords.any { core.contains(it) } && !core.contains("收入") && !core.contains("转入") && !core.contains("工资") ->
                TransactionType.EXPENSE
            incomeKeywords.any { core.contains(it) } -> TransactionType.INCOME
            expenseKeywords.any { core.contains(it) } -> TransactionType.EXPENSE
            else -> null
        }
    }

    private fun detectUnderlyingPlatform(body: String): PaymentPlatform {
        return when {
            body.contains("财付通") || body.contains("微信支付") || body.contains("微信零钱") -> PaymentPlatform.WECHAT
            body.contains("支付宝") || body.contains("蚂蚁") -> PaymentPlatform.ALIPAY
            body.contains("美团") -> PaymentPlatform.MEITUAN
            body.contains("京东") || body.contains("网银在线") -> PaymentPlatform.JD_PAY
            body.contains("云闪付") || body.contains("银联") -> PaymentPlatform.UNIONPAY
            else -> PaymentPlatform.BANK_CARD
        }
    }

    private fun buildAccountHint(bankName: String, body: String, cardTail: String?): String {
        val cardType = when {
            bankName.contains("信用卡") -> ""
            body.contains("信用卡") -> "信用卡"
            body.contains("储蓄卡") || body.contains("借记卡") -> "储蓄卡"
            else -> ""
        }
        val tailPart = if (cardTail != null) "($cardTail)" else ""
        return "$bankName$cardType$tailPart"
    }

    private fun extractMerchant(
        body: String,
        bankName: String,
        platform: PaymentPlatform,
        type: TransactionType
    ): String {
        for (regex in smsMerchantRegexes) {
            for (match in regex.findAll(body)) {
                val candidate = match.groupValues.getOrNull(1)?.trim()
                if (!candidate.isNullOrBlank() &&
                    candidate.length >= 2 &&
                    !AmountExtractor.isDateLikeMerchantCandidate(candidate) &&
                    !AmountExtractor.isBankCardMerchantPlaceholder(candidate)
                ) {
                    return candidate
                }
            }
        }
        if (type == TransactionType.INCOME && (body.contains("工资") || body.contains("代发"))) {
            return "${bankName}工资代发"
        }
        if (type == TransactionType.REFUND) {
            return when (platform) {
                PaymentPlatform.WECHAT -> "微信支付退款"
                PaymentPlatform.ALIPAY -> "支付宝退款"
                else -> "${bankName}退款"
            }
        }
        return when (platform) {
            PaymentPlatform.WECHAT -> if (type == TransactionType.INCOME) "微信提现/入账" else "微信支付(财付通)"
            PaymentPlatform.ALIPAY -> if (type == TransactionType.INCOME) "支付宝入账" else "支付宝快捷支付"
            PaymentPlatform.MEITUAN -> "美团支付"
            PaymentPlatform.JD_PAY -> "京东支付"
            PaymentPlatform.UNIONPAY -> "银联/云闪付"
            else -> when (type) {
                TransactionType.EXPENSE -> "${bankName}消费"
                TransactionType.INCOME -> "${bankName}入账"
                TransactionType.TRANSFER -> "${bankName}转账/还款"
                TransactionType.REFUND -> "${bankName}退款"
            }
        }
    }
}
